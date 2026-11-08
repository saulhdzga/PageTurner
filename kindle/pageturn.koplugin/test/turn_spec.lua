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

-- The harness also exercises the screenshot path and upload. Those need a
-- mutable settings table, a fake filesystem and a fake HTTP client, because a
-- stock interpreter has neither KOReader's lfs nor LuaSocket's HTTP stack.
local settings = {}
local SHOT_DIR = "/tmp/pageturn-shots-test"
local shot_sizes = {}
local shot_mtimes = {}

local function fake_dir_iter(state, _)
    state.i = state.i + 1
    return state.names[state.i]
end

local fake_lfs = {
    dir = function(path)
        if path ~= SHOT_DIR then
            return nil, "not found"
        end
        local names = {}
        for name in pairs(shot_sizes) do
            names[#names + 1] = name
        end
        table.sort(names)
        return fake_dir_iter, { i = 0, names = names }
    end,
    attr = function(path)
        local name = path:match("([^/]+)$")
        if shot_sizes[name] == nil then
            return nil
        end
        return { size = shot_sizes[name], modification = shot_mtimes[name] or 0 }
    end,
}

local requested = nil
local function fake_request(request)
    requested = request
    return 1, 201, {}
end

package.loaded["libs/libkoreader-lfs"] = fake_lfs
package.loaded["datastorage"] = {
    getFullDataDir = function() return "/mnt/us/koreader" end,
}
package.loaded["ltn12"] = {
    source = { string = function(s) return s end },
}
package.loaded["socket.http"] = { request = fake_request }
package.loaded["ssl.https"] = { request = fake_request }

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

-- The status command reads the power device and the screensaver flag. Both are
-- plain fields/methods on KOReader's generic device, so the stub mirrors them.
local power = {
    capacity = 69,
    charging = false,
    charged = false,
}
function power:getCapacity() return self.capacity end
function power:isCharging() return self.charging end
function power:isCharged() return self.charged end
function power:getIntensity() return 0 end
local device = {
    screen_saver_mode = false,
    getPowerDevice = function() return power end,
    hasFrontlight = function() return false end,
    canSuspend = function() return true end,
}
package.loaded["device"] = device

G_reader_settings = {
    readSetting = function(_, key) return settings[key] end,
    saveSetting = function(_, key, value) settings[key] = value end,
    delSetting = function(_, key) settings[key] = nil end,
    isTrue = function(_, key) return settings[key] == true end,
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

-- ---------------------------------------------------------------- status

-- The heartbeat needs one cheap, complete line. Battery is cached by
-- KOReader's power device; the title comes from the props ReaderUI caches at
-- open time, not from a metadata re-read.
reader.doc_props = { display_title = "A test book" }
local status = plugin:statusJson()
check("status reports the page", status:find('"page":7', 1, true) ~= nil)
check("status reports the page count", status:find('"pages":99', 1, true) ~= nil)
check("status reports the battery", status:find('"battery":69', 1, true) ~= nil)
check("status reports the cached title",
    status:find('"title":"A test book"', 1, true) ~= nil)
check("status reports the plugin version",
    status:find('"version":"2026-11-08-heartbeat1"', 1, true) ~= nil)
check("status defaults to awake", status:find('"screen":"awake"', 1, true) ~= nil)
check("status defaults to not charging",
    status:find('"charging":false', 1, true) ~= nil)

device.screen_saver_mode = true
power.charged = true
status = plugin:statusJson()
check("status reports the screensaver",
    status:find('"screen":"sleeping"', 1, true) ~= nil)
check("status treats a full battery on power as charging",
    status:find('"charging":true', 1, true) ~= nil)

replied = nil
plugin:handleCommand("status")
check("status is dispatched", replied ~= nil
    and replied:find('"screen":"sleeping"', 1, true) ~= nil)

device.screen_saver_mode = false
power.charged = false
reader.doc_props = nil
status = plugin:statusJson()
check("status falls back to the file name as title",
    status:find('"title":"test.epub"', 1, true) ~= nil)

-- --------------------------------------------------------------- shots path

-- Exactly what frontend/ui/widget/screenshoter.lua resolves: the setting wins,
-- otherwise the data dir + /screenshots.
settings["screenshot_dir"] = nil
check("screenshot dir defaults to the data dir",
    plugin:screenshotDir() == "/mnt/us/koreader/screenshots")
settings["screenshot_dir"] = "/mnt/us/shots/"
check("configured screenshot dir wins and loses its trailing slash",
    plugin:screenshotDir() == "/mnt/us/shots")

-- ------------------------------------------------------- shots filesystem

os.execute("mkdir -p " .. SHOT_DIR)
os.execute("rm -f " .. SHOT_DIR .. "/*")
settings["screenshot_dir"] = SHOT_DIR

local function write_shot(name, body)
    local handle = io.open(SHOT_DIR .. "/" .. name, "wb")
    handle:write(body)
    handle:close()
    shot_sizes[name] = #body
    shot_mtimes[name] = 100
end

write_shot("old.png", "old")
write_shot("new.png", "newest")
shot_mtimes["old.png"] = 100
shot_mtimes["new.png"] = 200
-- Not a PNG: must not appear in the list, let alone be shared.
shot_sizes["notes.txt"] = 5
shot_mtimes["notes.txt"] = 300

local shots_json, shots_err = plugin:shotsJson()
check("shots lists the directory", shots_json ~= nil and shots_err == nil)
check("shots reports the newest first",
    shots_json and shots_json:find('"new.png"') < shots_json:find('"old.png"'))
check("shots skips non-png files", shots_json and shots_json:find("notes.txt") == nil)
check("shots reports sizes", shots_json and shots_json:find('"bytes":6') ~= nil)

-- ------------------------------------------------------------- sanitisation

local sanitised_names = {
    { "plain.png", true },
    { "Screenshot_2026-11-02_213000.png", true },
    { "../escape.png", false },
    { "sub/dir.png", false },
    { "sub\\dir.png", false },
    { "notes.txt", false },
    { ".hidden.png", false },
    { "bad:name.png", false },
    { "..", false },
}
for _, case in ipairs(sanitised_names) do
    requested, replied = nil, nil
    settings["pageturn_share_token"] = "token"
    plugin:handleCommand("share " .. case[1])
    if case[2] then
        check("sanitisation accepts " .. case[1],
            tostring(replied):match("^error: bad screenshot name") == nil)
    else
        check("sanitisation rejects " .. case[1],
            tostring(replied):match("^error: bad screenshot name") ~= nil and requested == nil)
    end
end

-- --------------------------------------------------------------- refusals

-- No token: refuse before reading anything or opening a socket.
requested, replied = nil, nil
settings["pageturn_share_token"] = nil
settings["pageturn_share_url"] = "https://lab.example"
plugin:handleCommand("share new.png")
check("share without a token is refused",
    replied == "error: share token not configured" and requested == nil)

-- A missing file is an error, not a raise that kills the poll loop.
requested, replied = nil, nil
settings["pageturn_share_token"] = "token"
plugin:handleCommand("share missing.png")
check("share of a missing file reports an error",
    replied == "error: not found: missing.png" and requested == nil)

-- ---------------------------------------------------------------- upload

requested, replied = nil, nil
plugin:handleCommand("share new.png")
check("share uploads the named file", replied == "ok: new.png")
check("share POSTs to /shots/", requested and requested.url == "https://lab.example/shots/")
check("share uses POST", requested and requested.method == "POST")
check("share sends the token header",
    requested and requested.headers["X-PageTurn-Token"] == "token")
check("share sends the filename header",
    requested and requested.headers["X-Filename"] == "new.png")
check("share sends the file body", requested and requested.source == "newest")
check("share does not follow redirects", requested and requested.redirect == false)

-- `last` picks the newest file in the directory.
requested, replied = nil, nil
plugin:handleCommand("share last")
check("share last uploads the newest screenshot",
    replied == "ok: new.png" and requested and requested.headers["X-Filename"] == "new.png")

-- The cwasync server is the fallback host, so the device needs one less key.
requested, replied = nil, nil
settings["pageturn_share_url"] = nil
settings["cwasync"] = { server = "https://books.example.dev/" }
plugin:handleCommand("share old.png")
check("share falls back to the cwasync server",
    replied == "ok: old.png"
        and requested and requested.url == "https://books.example.dev/shots/")

if failed > 0 then
    print(string.format("%d check(s) failed", failed))
    os.exit(1)
end
print("all checks passed")
