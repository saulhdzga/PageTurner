--[[--
    Pins the two behaviours that have no visible effect on the device: a
    successful page turn is reported to KOReader as user activity (and nothing
    else is), and the current page can be read back as text.

    Why this needs a test: the firmware sleeps after `auto_suspend_timeout_seconds`
    (300s on the reference device) with no evdev input, and a turn arrives on a
    UDP socket, so the reset is a single side effect with no visible reply. A
    silent regression would show up as "it sleeps mid-book again" weeks later.

    Run from the plugin directory with a stock interpreter:

        lua5.1 test/turn_spec.lua

    KOReader is stubbed rather than imported: this checks our control flow, not
    KOReader's.
]]

local hook_calls = 0

local UIManager = {
    event_hook = {
        execute = function(_, name)
            if name == "InputEvent" then
                hook_calls = hook_calls + 1
            end
        end,
    },
    scheduleIn = function() end,
    unschedule = function() end,
}

local WidgetContainer = {}
function WidgetContainer:extend(o)
    o = o or {}
    return setmetatable(o, { __index = self })
end

local reader = {
    document = { file = "/mnt/us/documents/test.epub" },
    handleEvent = function() end,
}

package.loaded["ui/event"] = { new = function(_, name) return { name = name } end }
package.loaded["ui/widget/infomessage"] = { new = function() return {} end }
package.loaded["ui/uimanager"] = UIManager
package.loaded["ui/widget/container/widgetcontainer"] = WidgetContainer
package.loaded["logger"] = { dbg = function() end, info = function() end, warn = function() end }
package.loaded["socket"] = {}
package.loaded["gettext"] = function(s) return s end
package.loaded["apps/reader/readerui"] = { instance = reader }

G_reader_settings = {
    readSetting = function() return nil end,
    isTrue = function() return false end,
}

local PageTurn = dofile("main.lua")
local plugin = setmetatable({}, { __index = PageTurn })

-- reply() needs a live socket; capture the text instead of sending it.
local replied = nil
function plugin:reply(message) replied = message end

local failed = 0
local function check(label, condition)
    print(string.format("%s %s", condition and "PASS" or "FAIL", label))
    if not condition then
        failed = failed + 1
    end
end

-- A turn that happened is a reader who is present.
hook_calls, replied = 0, nil
plugin:turn(1)
check("successful turn replies ok", replied == "ok")
check("successful turn reports activity once", hook_calls == 1)

-- A turn that failed proves nothing about the reader.
hook_calls, replied = 0, nil
reader.handleEvent = function() error("boom") end
plugin:turn(1)
check("failed turn replies with the error", tostring(replied):match("^error: ") ~= nil)
check("failed turn reports no activity", hook_calls == 0)

-- No document open: nothing was read, so nothing to report.
hook_calls, replied = 0, nil
reader.document = nil
plugin:turn(1)
check("turn without a document replies an error", replied == "error: no document")
check("turn without a document reports no activity", hook_calls == 0)

-- ---------------------------------------------------------------- page text

-- Document:getPageText() is the PDF path and returns nothing for an EPUB; a
-- rolling document exposes a page through xpointers. Pin both that path and the
-- screen-selection fallback used for the last page, whose next-page xpointer
-- does not exist.
reader.getCurrentPage = function() return 7 end
reader.view = { dimen = { x = 0, y = 0, w = 600, h = 800 } }
reader.document = { file = "/mnt/us/documents/test.epub" }
reader.document.getPageCount = function() return 99 end

local xpointer_calls = 0
local position_calls = 0
reader.document.getPageXPointer = function(_, page)
    if page == 7 then return "xp.7" end
    if page == 8 then return "xp.8" end
    return nil
end
reader.document.getTextFromXPointers = function(_, from, to, third)
    xpointer_calls = xpointer_calls + 1
    -- For xpointers the third parameter is draw_selection, so it must be absent:
    -- passing true would flash a selection on every poll.
    check("xpointer path passes no draw argument", third == nil)
    return "  Uno.\nDos.  "
end
reader.document.getTextFromPositions = function(_, from, to, no_draw)
    position_calls = position_calls + 1
    check("fallback does not draw a selection", no_draw == true)
    check("fallback spans the view", from.x == 0 and from.y == 0 and to.x == 600 and to.y == 800)
    return { text = "Ultima pagina.", pos0 = "xp.last", pos1 = "xp.end" }
end

local json, err = plugin:pageTextJson()
check("page text returns a reply", json ~= nil and err == nil)
check("page text uses the xpointer path first", xpointer_calls == 1 and position_calls == 0)
check("page text reports the page", json and json:match('"page":7') ~= nil)
check("page text reports the page count", json and json:match('"pages":99') ~= nil)
check("page text carries the page xpointers", json and json:match('"pos0":"xp%.7"') ~= nil)
check("page text escapes newlines", json and json:find("\n") == nil)

-- Last page: getPageXPointer(page + 1) is nil, so the xpointer span cannot be
-- formed and the visible rectangle is used instead.
reader.document.getPageXPointer = function(_, page)
    if page == 7 then return "xp.7" end
    return nil
end
xpointer_calls, position_calls = 0, 0
json = plugin:pageTextJson()
check("last page falls back to the screen selection", position_calls == 1)
check("last page still reports text", json and json:match("Ultima pagina") ~= nil)

local saved = reader.document
reader.document = nil
local missing, missing_err = plugin:pageTextJson()
check("no document replies an error", missing == nil and missing_err == "no document")
reader.document = saved

if failed > 0 then
    print(string.format("%d check(s) failed", failed))
    os.exit(1)
end
print("all checks passed")
