--[[--
    Pins the one behaviour that is invisible to `diag`: a successful page turn
    is reported to KOReader as user activity, and nothing else is.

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

if failed > 0 then
    print(string.format("%d check(s) failed", failed))
    os.exit(1)
end
print("all checks passed")
