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
local warnings = {}
local function warn(...)
    local parts = {}
    for i = 1, select("#", ...) do
        parts[#parts + 1] = tostring(select(i, ...))
    end
    warnings[#warnings + 1] = table.concat(parts, " ")
end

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
local OPDS_DIR = "/tmp/pageturn-opds-test"
package.loaded["datastorage"] = {
    getFullDataDir = function() return "/mnt/us/koreader" end,
    getSettingsDir = function() return OPDS_DIR end,
}
package.loaded["ltn12"] = {
    source = { string = function(s) return s end },
}
package.loaded["socket.http"] = { request = fake_request }
package.loaded["ssl.https"] = { request = fake_request }

-- Captures the InfoMessages the selection path shows; declared before the
-- UIManager stub because that closure captures it.
local shown = {}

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
    show = function(_, widget) shown[#shown + 1] = widget end,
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
package.loaded["ui/widget/infomessage"] = {
    new = function(_, options)
        return { text = options and options.text }
    end,
}
-- The selection path reports every dead end as an InfoMessage; capturing the
-- text is how these checks see the message the reader would.
-- Forward-declared: sendto refers to the table it is part of.
local fake_udp
fake_udp = {
    sent = {},
    fail_send = false,
    setsockname = function() return 1 end,
    settimeout = function() end,
    close = function() end,
    sendto = function(_, data, host, port)
        if fake_udp.fail_send then
            return nil, "test: send failed"
        end
        fake_udp.sent[#fake_udp.sent + 1] = {
            data = data, host = host, port = port,
        }
        return #data
    end,
    receivefrom = function() return nil end,
}
package.loaded["socket"] = { udp4 = function() return fake_udp end }
package.loaded["ui/uimanager"] = UIManager
package.loaded["ui/widget/container/widgetcontainer"] = WidgetContainer
package.loaded["logger"] = {
    dbg = function() end,
    info = function() end,
    warn = warn,
}
package.loaded["gettext"] = function(s) return s end
package.loaded["apps/reader/readerui"] = { instance = reader }
local dispatcher_actions = {}
package.loaded["dispatcher"] = {
    registerAction = function(_, name, value)
        dispatcher_actions[name] = value
    end,
}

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

-- Dispatcher actions are the native gesture-manager seam. They must exist even
-- before Read along registers a phone, because KOReader builds its gesture menu
-- from these entries.
plugin:init()
local play_action = dispatcher_actions["pageturn_phone_play"]
local pause_action = dispatcher_actions["pageturn_phone_pause"]
check("dispatcher registers play phone audio", play_action ~= nil)
check("dispatcher registers pause phone audio", pause_action ~= nil)
check("play action is labelled for the reader",
    play_action and play_action.title == "Play phone audio")
check("pause action is labelled for the reader",
    pause_action and pause_action.title == "Pause phone audio")
check("play action uses the documented event",
    play_action and play_action.category == "none"
        and play_action.event == "PageTurnPhonePlay" and play_action.general == true)
check("pause action uses the documented event",
    pause_action and pause_action.category == "none"
        and pause_action.event == "PageTurnPhonePause" and pause_action.general == true)
check("no toggle dispatcher action is registered",
    dispatcher_actions["pageturn_phone_toggle"] == nil)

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
    status:find('"version":"2026-12-05-media2"', 1, true) ~= nil)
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

-- --------------------------------------------------------------- udp auth

-- The crypto is checked against RFC 4231, not against the Java side: two
-- implementations can agree on the same wrong bytes. The VECTOR lines are the
-- three cases tools/auth-check.py and UdpAuthCheck.java also print.
local Udauth = dofile("udauth.lua")
local auth_key_hex = "000102030405060708090a0b0c0d0e0f"
    .. "101112131415161718191a1b1c1d1e1f"
local auth_key = Udauth.hex_to_bytes(auth_key_hex)

local function check_hmac(label, key, data, expected)
    local actual = Udauth.hmac_hex(key, data)
    check("RFC4231 " .. label, actual == expected)
end

check_hmac("1", string.rep(string.char(11), 20), "Hi There",
    "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")
check_hmac("2", "Jefe", "what do ya want for nothing?",
    "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
check_hmac("3", string.rep(string.char(170), 20), string.rep(string.char(221), 50),
    "773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe")
local long_key = {}
for i = 1, 25 do
    long_key[i] = string.char(i)
end
check_hmac("4", table.concat(long_key), string.rep(string.char(205), 50),
    "82558a389a443c0ea4cc819899f2083a85f0faa3e578f8077a2e3ff46729665b")
check_hmac("6", string.rep(string.char(170), 131),
    "Test Using Larger Than Block-Size Key - Hash Key First",
    "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54")
check_hmac("7", string.rep(string.char(170), 131),
    "This is a test using a larger than block-size key and a larger than "
        .. "block-size data. The key needs to be hashed before being used by "
        .. "the HMAC algorithm.",
    "9b09ffa71b942fcb27635fbcd5b0e944bfdc63644f0713938a7f51535c3a35e2")

for _, vector in ipairs({
    { 1, "next" },
    { 2, "status" },
    { 4294967297, "text" },
}) do
    print(string.format("VECTOR %d %s %s", vector[1], vector[2],
        Udauth.mac_hex(auth_key, vector[1], vector[2])))
end

-- Future state from the earlier sections must not leak into these cases.
reader.document = { file = "/mnt/us/documents/auth.epub" }
reader.handleEvent = function() end
local function reset_settings()
    for key in pairs(settings) do
        settings[key] = nil
    end
end
local function signed(counter, payload)
    return Udauth.format(auth_key, counter, payload)
end

-- No key: exactly today's plain protocol.
reset_settings()
replied, warnings = nil, {}
plugin:handleCommand("next", "10.0.0.1", 4000)
check("no key: plain command is honoured", replied == "ok")
check("no key: nothing is logged as unauthenticated", #warnings == 0)

-- Pairing stores the key and resets the replay state. The message is
-- unauthenticated; it is accepted because the plugin has no key yet.
reset_settings()
replied = nil
plugin:handleCommand("pair pt1 " .. auth_key_hex, "10.0.0.2", 4000)
check("pairing stores the key", settings["pageturn_udp_key"] == auth_key_hex)
check("pairing replies ok: paired", replied == "ok: paired")

replied = nil
plugin:handleCommand("pair pt1 " .. string.rep("ab", 32), "10.0.0.2", 4000)
check("pairing cannot replace an existing key", replied == "error: already paired")

-- A well-signed packet is accepted and the payload is what runs.
replied = nil
plugin:handleCommand(signed(1, "ping"), "10.0.0.3", 4000)
check("valid signed packet is accepted", replied == "pong")

-- A wrong MAC is refused even with strict off.
replied, warnings = nil, {}
plugin:handleCommand("pt1 2 " .. string.rep("0", 64) .. " next", "10.0.0.4", 4000)
check("bad MAC is refused", replied == "error: auth failed")
check("bad MAC is logged", #warnings > 0)

-- Replays are refused by counter, not by timestamp.
replied = nil
local replay_wire = signed(1, "next")
plugin:handleCommand(replay_wire, "10.0.0.5", 4000)
check("first signed datagram is accepted", replied == "ok")
replied = nil
plugin:handleCommand(replay_wire, "10.0.0.5", 4000)
check("replayed counter is refused", replied == "error: auth replay")

-- Out of order inside the window is accepted once; the same counter again is
-- not. The window is what keeps a reordered UDP datagram from being lost.
replied = nil
plugin:handleCommand(signed(10, "next"), "10.0.0.6", 4000)
check("high counter is accepted", replied == "ok")
replied = nil
plugin:handleCommand(signed(9, "next"), "10.0.0.6", 4000)
check("out-of-order counter inside the window is accepted", replied == "ok")
replied = nil
plugin:handleCommand(signed(9, "next"), "10.0.0.6", 4000)
check("the out-of-order counter cannot be reused", replied == "error: auth replay")

-- Older than the window is a replay even though it was never seen.
replied = nil
plugin:handleCommand(signed(100, "next"), "10.0.0.7", 4000)
check("window baseline is accepted", replied == "ok")
replied = nil
plugin:handleCommand(signed(20, "next"), "10.0.0.7", 4000)
check("counter older than the window is refused", replied == "error: auth replay")

-- Strict mode is the switch that stops an unsigned device.
settings["pageturn_udp_strict"] = true
replied, warnings = nil, {}
plugin:handleCommand("next", "10.0.0.8", 4000)
check("strict mode refuses an unsigned command", replied == "error: auth required")
check("strict refusal is logged", #warnings > 0)
replied = nil
plugin:handleCommand(signed(1, "next"), "10.0.0.8", 4000)
check("strict mode still accepts a signed command", replied == "ok")

-- Non-strict with a key is the half-upgraded pair: honoured, but visible in
-- the log so the rollout can be diagnosed from a distance.
settings["pageturn_udp_strict"] = nil
replied, warnings = nil, {}
plugin:handleCommand("next", "10.0.0.9", 4000)
check("non-strict honours an unsigned command", replied == "ok")
local unsigned_logged = false
for _, line in ipairs(warnings) do
    if line:find("unsigned command honoured", 1, true) then
        unsigned_logged = true
    end
end
check("non-strict logs the unsigned command", unsigned_logged)

-- A malformed pt1 packet must not fall through to the plain-command path.
replied = nil
plugin:handleCommand("pt1 not-a-counter", "10.0.0.10", 4000)
check("malformed envelope is refused", replied == "error: auth malformed")

-- Signed bytes with no key: the plugin can never verify them, so it says so
-- rather than executing the payload.
reset_settings()
replied = nil
plugin:handleCommand(signed(1, "next"), "10.0.0.11", 4000)
check("signed packet without a key is refused", replied == "error: not paired")

reset_settings()
replied = nil
plugin:handleCommand("pair pt1 abc", "10.0.0.12", 4000)
check("pairing rejects a short key", replied == "error: pairing needs 64 hex characters")

-- ------------------------------------------------------- selection jumps

-- The selection dialog belongs to the reader instance and the push uses the
-- process-wide socket, so this section drives both pieces the way KOReader
-- would: register the entry, then invoke the callback it built.
local selection_doc = {
    file = "/mnt/us/documents/selection.epub",
    getPageFromXPointer = function(_, xp)
        return xp == "sel.0" and 12 or 0
    end,
    extendXPointersToSentenceSegment = function(_, pos0, pos1)
        return {
            text = "Hola, dijo ella, desde la ventana.\n ",
            pos0 = pos0 .. "ext",
            pos1 = pos1 .. "ext",
        }
    end,
}
local registrations = {}
local selection_ui = {
    rolling = true,
    document = selection_doc,
    getCurrentPage = function() return 12 end,
    highlight = {
        addToHighlightDialog = function(_, key, factory)
            registrations[#registrations + 1] = { key = key, factory = factory }
        end,
    },
}

reset_settings()
fake_udp.sent = {}
plugin.ui = selection_ui
plugin.document = selection_doc
plugin.selectionEntryAdded = nil
plugin:addToHighlightDialog()
plugin:addToHighlightDialog()
check("selection entry is registered once", #registrations == 1)
check("selection entry uses the documented key",
    registrations[1] and registrations[1].key == "13_start_here")

local function selectionThis(text, pos0, pos1)
    return {
        ui = selection_ui,
        document = selection_doc,
        selected_text = { text = text, pos0 = pos0 or "sel.0", pos1 = pos1 or "sel.1" },
        highlightFromHoldPos = function() end,
        closed = 0,
        onClose = function(self) self.closed = self.closed + 1 end,
    }
end

local function pressSelection(this)
    local entry = registrations[1].factory(this)
    check("selection entry is labelled for the reader",
        entry ~= nil and entry.text == "Start audiobook here")
    entry.callback()
end

-- No phone has opened Read along yet: the reader sees why and nothing is sent.
shown = {}
local this = selectionThis("Una frase larga que se puede buscar en el audiolibro")
pressSelection(this)
check("missing listener shows a message", #shown == 1
    and tostring(shown[1].text):find("has not registered", 1, true) ~= nil)
check("missing listener sends nothing", #fake_udp.sent == 0)
check("missing listener leaves the dialog open", this.closed == 0)
local selection_no_peer_text = tostring(shown[1].text)
check("selection keeps its original no-phone text",
    selection_no_peer_text:find(
        "The phone has not registered for jumps yet.", 1, true) ~= nil)

-- Playback gestures share the registered-peer check; with no listener they
-- must report and send nothing rather than raising.
shown = {}
fake_udp.sent = {}
plugin:onPageTurnPhonePlay()
plugin:onPageTurnPhonePause()
check("media gesture without a listener sends nothing", #fake_udp.sent == 0)
check("media gesture without a listener reports", #shown == 2
    and tostring(shown[1].text):find("has not registered", 1, true) ~= nil
    and tostring(shown[2].text):find("has not registered", 1, true) ~= nil)

-- The app's listen command records the address and port, and the reply names
-- both halves of the rule: the IP comes from the datagram, the port from here.
plugin.port = 9099
plugin:start()
replied = nil
plugin:handleCommand("listen 41234", "10.0.0.9", 4000)
check("listen is accepted with a port", replied == "ok: listening")
replied = nil
plugin:handleCommand("listen 0", "10.0.0.9", 4000)
check("listen rejects a port out of range", replied == "error: listen needs a port")
replied = nil
plugin:handleCommand("listen", "10.0.0.9", 4000)
check("listen rejects a missing port", replied == "error: listen needs a port")

-- Unpaired: the same plain protocol as every other command.
reset_settings()
shown = {}
fake_udp.sent = {}
this = selectionThis("Una frase larga que se puede buscar en el audiolibro")
pressSelection(this)
check("unpaired push sends one datagram", #fake_udp.sent == 1)
local first_push = fake_udp.sent[1]
check("push goes to the registered address",
    first_push and first_push.host == "10.0.0.9" and first_push.port == 41234)
check("push is unsigned without a key",
    first_push and first_push.data:match("^seek ") ~= nil)
check("push carries the selection page", first_push
    and first_push.data:find('"page":12', 1, true) ~= nil)
check("push carries both xpointers", first_push
    and first_push.data:find('"pos0":"sel%.0"') ~= nil
    and first_push.data:find('"pos1":"sel%.1"') ~= nil)
check("a completed push closes the selection dialog", this.closed == 1)

-- A short selection is widened to its sentence: two words match too many
-- places for the app to choose between.
fake_udp.sent = {}
this = selectionThis("Hola.", "sel.0", "sel.1")
pressSelection(this)
check("short selection is expanded to the sentence", fake_udp.sent[1]
    and fake_udp.sent[1].data:find("Hola, dijo ella, desde la ventana.", 1, true) ~= nil)
check("expansion uses the extended xpointers", fake_udp.sent[1]
    and fake_udp.sent[1].data:find('"pos0":"sel%.0ext"') ~= nil
    and fake_udp.sent[1].data:find('"pos1":"sel%.1ext"') ~= nil)

-- A long selection is already distinctive; changing it would make the
-- confirmation name words the reader did not select.
fake_udp.sent = {}
this = selectionThis("Una frase larga que se puede buscar en el audiolibro")
pressSelection(this)
check("long selection is not rewritten", fake_udp.sent[1]
    and fake_udp.sent[1].data:find("Una frase larga que se puede buscar", 1, true) ~= nil)

-- Paired: the push uses the same envelope the app sends, with its own counter.
reset_settings()
replied = nil
plugin:handleCommand("pair pt1 " .. auth_key_hex, "10.0.0.13", 4000)
check("selection test pairs the plugin", replied == "ok: paired")
fake_udp.sent = {}
this = selectionThis("Palabras que identifican la posicion elegida")
pressSelection(this)
local signed_push = fake_udp.sent[1] and fake_udp.sent[1].data
local envelope = signed_push and Udauth.parse_envelope(signed_push)
check("paired push is an envelope", envelope ~= nil)
check("paired push uses counter 1", envelope ~= nil and envelope.counter == 1)
check("paired push signs the seek payload", envelope ~= nil
    and Udauth.mac_hex(auth_key, envelope.counter, envelope.payload) == envelope.mac
    and envelope.payload:match("^seek ") ~= nil)
fake_udp.sent = {}
pressSelection(selectionThis("Palabras que identifican la posicion elegida"))
local second = fake_udp.sent[1] and Udauth.parse_envelope(fake_udp.sent[1].data)
check("each push advances the counter", second ~= nil and second.counter == 2)

-- --------------------------------------------------------- phone playback

-- The same registered peer receives explicit play/pause pushes. Plain when
-- unpaired; the signed form is checked below.
reset_settings()
fake_udp.sent = {}
plugin:onPageTurnPhonePlay()
plugin:onPageTurnPhonePause()
check("play action pushes media play", fake_udp.sent[1]
    and fake_udp.sent[1].data == "media play")
check("pause action pushes media pause", fake_udp.sent[2]
    and fake_udp.sent[2].data == "media pause")
check("media pushes use the registered peer", fake_udp.sent[1]
    and fake_udp.sent[1].host == "10.0.0.9" and fake_udp.sent[1].port == 41234)

-- Paired media pushes carry the same authenticated envelope and counter stream
-- as selection jumps, so the phone can reject forged playback controls.
reset_settings()
plugin:handleCommand("pair pt1 " .. auth_key_hex, "10.0.0.14", 4000)
fake_udp.sent = {}
plugin:onPageTurnPhonePlay()
plugin:onPageTurnPhonePause()
local play_envelope = fake_udp.sent[1] and Udauth.parse_envelope(fake_udp.sent[1].data)
local pause_envelope = fake_udp.sent[2] and Udauth.parse_envelope(fake_udp.sent[2].data)
check("paired media push is signed", play_envelope ~= nil)
check("paired media push carries media play",
    play_envelope and play_envelope.payload == "media play")
check("paired media push carries media pause",
    pause_envelope and pause_envelope.payload == "media pause")
check("paired media pushes advance the counter",
    play_envelope and pause_envelope
        and pause_envelope.counter == play_envelope.counter + 1)
check("paired media push signs media play",
    play_envelope ~= nil
        and Udauth.mac_hex(auth_key, play_envelope.counter, play_envelope.payload)
            == play_envelope.mac)
check("media pushes persist the shared push counter",
    pause_envelope ~= nil
        and settings["pageturn_udp_push_counter"] == pause_envelope.counter)
check("unknown media action is refused",
    plugin:pushMedia("toggle") == false and #fake_udp.sent == 2)

-- A send the socket refuses is reported, never raised.
fake_udp.fail_send = true
shown = {}
this = selectionThis("Palabras que identifican la posicion elegida")
pressSelection(this)
check("a failed push shows a message", #shown == 1
    and tostring(shown[1].text):find("Could not reach the phone", 1, true) ~= nil)
check("a failed push leaves the dialog open", this.closed == 0)
fake_udp.fail_send = false

-- Not in a book: the plugin says so instead of pushing from nowhere.
reader.document = nil
shown = {}
fake_udp.sent = {}
pressSelection(selectionThis("Palabras que identifican la posicion elegida"))
check("selection outside a book shows a message", #shown == 1
    and tostring(shown[1].text):find("Open a book first", 1, true) ~= nil)
check("selection outside a book sends nothing", #fake_udp.sent == 0)
reader.document = { file = "/mnt/us/documents/test.epub" }

-- ----------------------------------------------------- download credentials

os.execute("mkdir -p " .. OPDS_DIR)
local opds_file = assert(io.open(OPDS_DIR .. "/opds.lua", "w"))
opds_file:write([[return { ["servers"] = {
    [1] = { ["title"] = "bookorbit", ["url"] = "https://books.example.dev/api/v1/opds",
            ["username"] = "orbit", ["password"] = "orbit-pass" },
    [2] = { ["title"] = "cwa", ["url"] = "https://books.example.dev/opds",
            ["username"] = "cwa", ["password"] = "cwa-pass" },
} }]])
opds_file:close()
settings["cwasync"] = {
    server = "https://books.example.dev/", username = "legacy", password = "legacy-pass",
}

local cred_user, cred_pass = plugin:credentialsFor(
    "https://books.example.dev/api/v1/opds/12/download?fileId=3")
check("BookOrbit fetch uses its OPDS catalog credentials",
    cred_user == "orbit" and cred_pass == "orbit-pass")
cred_user, cred_pass = plugin:credentialsFor("https://books.example.dev/opds/12/download")
check("CWA fetch uses the CWA OPDS catalog credentials",
    cred_user == "cwa" and cred_pass == "cwa-pass")
cred_user, cred_pass = plugin:credentialsFor("https://other.example/opds/1/download")
check("fetch from an unknown server has no credentials",
    cred_user == nil and cred_pass == nil)

os.remove(OPDS_DIR .. "/opds.lua")
cred_user, cred_pass = plugin:credentialsFor("https://books.example.dev/opds/12/download")
check("cwasync credentials are the fallback without an OPDS catalog",
    cred_user == "legacy" and cred_pass == "legacy-pass")
local fetch_ok, fetch_err = plugin:fetchBook(
    "https://unknown.example/opds/1/download|book.epub")
check("fetch from an unknown server reports missing credentials",
    fetch_ok == false and tostring(fetch_err):find("no credentials", 1, true) ~= nil)
os.execute("rm -rf " .. OPDS_DIR)

plugin:stop()

if failed > 0 then
    print(string.format("%d check(s) failed", failed))
    os.exit(1)
end
print("all checks passed")
