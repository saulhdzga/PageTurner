local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local Dispatcher = require("dispatcher")
local logger = require("logger")
local socket = require("socket")
local ltn12 = require("ltn12")
local _ = require("gettext")

-- Sibling module: KOReader's plugin loader dofile()s main.lua, so the chunk
-- name carries the plugin directory while the working directory does not.
local module_dir = debug.getinfo(1, "S").source:match("^@(.*[/\\])") or ""
local Udauth = dofile(module_dir .. "udauth.lua")

--[[
    Remote control over UDP, global scope.

    One listener for the whole session: page turns while a book is open, and
    library answers when none is. Being global rather than document-scoped
    means the socket binds once at startup instead of on every document open,
    which removes the "address already in use" failure the old document-only
    plugin had to work around.

    Commands (plain text datagrams, default port 9099):

      ping                -> "pong"
      next / prev         -> "ok", or "error: no document"
      ok                  -> "ok" (no-op, kept for compatibility)
      status              -> JSON: reading state, battery, screen, version
      text                -> JSON: the words on screen, for read-along
      listen <port>       -> "ok: listening"; records where selection jumps go
      list                -> JSON array of recent books (reading history)
      ls [path]           -> JSON array of installed documents
      open <path>         -> "ok:<api>" or "error: <reason>"
      shots               -> JSON array of screenshots ({name, bytes})
      share <name|last>   -> "ok: <name>" or "error: <reason>"
      diag                -> JSON describing which UI APIs exist
      help                -> command summary

    Pairing is the one unauthenticated message the plugin accepts:

      pair pt1 <64 hex chars>

    It is honoured only while no key is stored, so it establishes the first
    pairing but cannot silently replace an existing one. After that every
    command may arrive as "pt1 <counter> <mac> <command>" (HMAC-SHA256 over
    "pt1\n<counter>\n<command>"). With a key and the strict flag, unsigned
    commands are refused; without strict they are logged and honoured, which
    is what keeps a half-upgraded phone working.

    Screenshots go to the lab over HTTPS with a shared token, because the
    device has no Cloudflare Access credentials. The upload route (/shots*) is
    public for reads and token-gated for writes; see docs/protocol.md and
    ops/shots/README.md for the tradeoff.

    Selection jumps and phone playback are the pushes the plugin sends.
    `listen <port>` records the phone that opened a read-along session.
    "Start audiobook here" pushes one `seek {...}` datagram, while the
    Dispatcher actions "Play phone audio" and "Pause phone audio" push
    `media play` or `media pause`. They are signed with the same envelope when
    a key is paired.

    Every handler is pcall-wrapped and the scheduled tick never raises: an
    error inside a UIManager task takes the whole application down.
]]

local DEFAULT_PORT = 9099
local POLL_INTERVAL = 0.1
local MAX_HISTORY = 20
local MAX_DOCUMENTS = 200
local MAX_SCREENSHOTS = 200
local DOCUMENTS_ROOT = "/mnt/us/documents"
-- Out-of-order datagrams this far behind the high-water mark are still
-- accepted, once. Older than that is indistinguishable from a replay.
local COUNTER_WINDOW = 64
-- A selection shorter than this cannot be told apart from the same letters
-- elsewhere in the book, so it is widened to its sentence before the push.
local SHORT_SELECTION = 20
-- Dialog key: KOReader sorts these, and 13_ keeps the built-in Search entry
-- last while placing this one before it.
local SELECTION_DIALOG_KEY = "13_start_here"
-- The high-water mark is written to settings this many counters apart. One
-- write per datagram would put a settings-file write on the poll loop; a gap
-- of 32 bounds both the flash wear and the replay window across a crash.
local COUNTER_PERSIST_DELTA = 32
-- KOReader's data directory on a Kindle. Only a fallback: DataStorage knows
-- the real one, and the screenshoter honours an explicit screenshot_dir.
local DEFAULT_DATA_DIR = "/mnt/us/koreader"

-- Bumped on every change so `diag` can prove which build is actually loaded.
local PLUGIN_VERSION = "2026-12-05-media2"

-- KOReader opens all of these; anything else in the tree is cover art,
-- sidecars or the plugin itself.
local EBOOK_EXTENSIONS = {
    epub = true, kepub = true, mobi = true, azw = true, azw3 = true,
    pdf = true, fb2 = true, cbz = true, cbr = true, txt = true,
    html = true, htm = true, djvu = true, rtf = true, docx = true,
    xps = true, chm = true,
}

-- A global plugin is instantiated by both the file manager and the reader, but
-- only one socket can own the port. The binding lives at module level and the
-- first instance to start keeps it.
local shared = {
    udp = nil,
    running = false,
    owner = nil,
    -- Replay state is process-wide, like the socket: the reader and the file
    -- manager can both instantiate the plugin but only one stream of counters
    -- exists per source.
    counterWindow = nil,
    -- Highest counter seen, the value last written to settings, and the
    -- persisted baseline each new source host starts from.
    counterBase = nil,
    counterPersisted = 0,
    counterStart = nil,
    -- Where selection jumps are pushed. Registered by `listen <port>` from the
    -- phone that opened a read-along session; process-wide for the same reason
    -- the socket is, because `listen` may be handled by whichever instance owns
    -- the socket while the selection dialog belongs to the reader instance.
    peer = nil,
    -- Outgoing selection pushes are signed with their own counter. It is
    -- persisted on every push: a tap is rare, and reusing a counter after a
    -- restart would look exactly like the replay the app must reject.
    pushCounter = nil,
}

-- Scheduled on UIManager, so it must never raise. Assigned below.
local pollTick

local function esc(value)
    local s = tostring(value or "")
    s = s:gsub("\\", "\\\\"):gsub('"', '\\"'):gsub("[%c]", " ")
    return s
end

local function jsonStr(value)
    return '"' .. esc(value) .. '"'
end

-- Runs fn, returning default if it raises. Keeps a single bad KOReader API
-- from killing the listener mid-command.
local function try(fn, default)
    local ok, result = pcall(fn)
    if ok then
        return result
    end
    logger.warn("PageTurn: probe failed:", result)
    return default
end

-- A failure the reader has to see: a tap that did nothing is the worst answer,
-- so every dead end in the selection path says why on the device.
local function notify(text)
    UIManager:show(InfoMessage:new{ text = text })
end

-- ---------------------------------------------------------------- auth

-- The key is stored as 64 hex characters, the same spelling the app uses, so
-- the settings file is readable and a typo is caught by length/charset.
local function authKeyHex()
    local hex = G_reader_settings:readSetting("pageturn_udp_key")
    if type(hex) ~= "string" or #hex ~= 64 or hex:find("[^%x]") then
        return nil
    end
    return hex:lower()
end

local function authKey()
    local hex = authKeyHex()
    return hex and Udauth.hex_to_bytes(hex) or nil
end

local function strictEnabled()
    return G_reader_settings:isTrue("pageturn_udp_strict")
end

-- High-water mark loaded once. The plugin writes it every
-- COUNTER_PERSIST_DELTA accepted counters: after a crash at most that many
-- already-accepted datagrams sit above the persisted mark and could be
-- replayed, while the in-process window still refuses anything seen since the
-- restart. Writing on every datagram would put a settings-file write on the
-- poll loop, which is the wrong trade for a reading device.
local function counterBase()
    if shared.counterBase == nil then
        local stored = tonumber(G_reader_settings:readSetting("pageturn_udp_counter")) or 0
        shared.counterBase = stored
        shared.counterPersisted = stored
        -- A new source host starts from the persisted mark, not from the live
        -- maximum some other host moved: hosts have independent counters.
        shared.counterStart = stored
    end
    return shared.counterBase
end

local function resetAuthState()
    shared.counterWindow = Udauth.new_counter_window(COUNTER_WINDOW)
    shared.counterBase = 0
    shared.counterPersisted = 0
    shared.counterStart = 0
end

local function flushCounter()
    if shared.counterBase and shared.counterBase > shared.counterPersisted then
        G_reader_settings:saveSetting("pageturn_udp_counter", shared.counterBase)
        shared.counterPersisted = shared.counterBase
    end
end

local Device = nil
local function getDevice()
    if not Device then
        local ok, module = pcall(require, "device")
        if ok then
            Device = module
        end
    end
    return Device
end

-- The reader is a separate UI from the file manager; when a book is open its
-- instance is the one holding the document state.
local function getReader()
    local ok, instance = pcall(function()
        return require("apps/reader/readerui").instance
    end)
    if ok then
        return instance
    end
    return nil
end

-- The title ReaderUI already cached when the book opened. getProps() re-reads
-- the document's metadata, so it is only the fallback for the short window
-- before ReaderReady, not the path a heartbeat takes.
local function documentTitle(reader)
    if not (reader and reader.document) then
        return ""
    end
    local props = reader.doc_props
    if type(props) == "table" then
        local title = props.display_title
        if type(title) ~= "string" or title == "" then
            title = props.title
        end
        if type(title) == "string" and title ~= "" then
            return title
        end
    end
    local title = try(function() return reader.document:getProps().title end, nil)
    if type(title) == "string" and title ~= "" then
        return title
    end
    local file = reader.document.file
    if type(file) == "string" then
        return file:match("([^/]+)$") or file
    end
    return ""
end

local PageTurn = WidgetContainer:extend{
    name = "pageturn",
    is_doc_only = false,
}

-- Native gesture-manager actions. KOReader rebuilds its gesture menu from
-- Dispatcher registrations, so these must exist as soon as the plugin loads,
-- not only after Read along has registered a phone.
function PageTurn:onDispatcherRegisterActions()
    Dispatcher:registerAction("pageturn_phone_play", {
        category = "none",
        event = "PageTurnPhonePlay",
        title = _("Play phone audio"),
        general = true,
    })
    Dispatcher:registerAction("pageturn_phone_pause", {
        category = "none",
        event = "PageTurnPhonePause",
        title = _("Pause phone audio"),
        general = true,
    })
end

function PageTurn:init()
    self:onDispatcherRegisterActions()
    self.port = G_reader_settings:readSetting("pageturn_port") or DEFAULT_PORT
    -- The menu may not exist yet depending on which UI is constructing us.
    if self.ui and self.ui.menu then
        self.ui.menu:registerToMainMenu(self)
    end
    -- Same guard as QR Clipboard uses: the loader only passes a document to the
    -- reader instance, and the selection dialog only exists there.
    if self.document then
        self:addToHighlightDialog()
    end
    if G_reader_settings:isTrue("pageturn_autostart") then
        self:start()
    end
end

-- Fallback for a build where the document is attached after init. Registering
-- twice is harmless (the flag makes it a no-op) because the highlight dialog is
-- keyed by name, but a second call would still replace the same entry.
function PageTurn:onReaderReady()
    self:addToHighlightDialog()
end

-- Adds "Start audiobook here" to the text-selection dialog.
--
-- The callback receives the ReaderHighlight instance, not the plugin, so the
-- selection and the document are read from `this`. highlightFromHoldPos() is
-- what fills selected_text; a plain tap on the entry before a selection exists
-- cannot reach here because the dialog is only built for a selection.
function PageTurn:addToHighlightDialog()
    if self.selectionEntryAdded then
        return
    end
    local highlight = self.ui and self.ui.highlight
    if not (highlight and highlight.addToHighlightDialog) then
        return
    end
    self.selectionEntryAdded = true
    highlight:addToHighlightDialog(SELECTION_DIALOG_KEY, function(this)
        return {
            text = _("Start audiobook here"),
            callback = function()
                -- Same first step as QR Clipboard: fills selected_text from the
                -- hold position when the menu was built before a selection
                -- existed. A no-op otherwise.
                if this.highlightFromHoldPos then
                    pcall(this.highlightFromHoldPos, this)
                end
                -- Never let a tap take KOReader down: the handler runs inside
                -- the highlight dialog, and an uncaught error there closes the
                -- reader instead of showing an explanation.
                local ok, err = pcall(function()
                    self:startFromSelection(this)
                end)
                if not ok then
                    logger.warn("PageTurn: selection failed", err)
                    pcall(notify, _("PageTurn: could not read the selection."))
                end
            end,
        }
    end)
end

-- Pairing is the one message that cannot carry a MAC, because there is no
-- shared key yet. It is accepted only while no key is stored: that lets a
-- fresh plugin pair in one step, while an attacker on the LAN cannot replace
-- an existing pairing. The residual risk is a race during the first pairing,
-- which is acceptable on a home LAN and is why the app reports the result.
function PageTurn:pair(rest, host, port)
    local hex = rest:match("^pt1%s+(%x+)$")
    if not hex or #hex ~= 64 then
        self:reply("error: pairing needs 64 hex characters", host, port)
        return
    end
    if authKeyHex() then
        logger.warn("PageTurn: pairing refused; a key is already stored")
        self:reply("error: already paired", host, port)
        return
    end
    G_reader_settings:saveSetting("pageturn_udp_key", hex:lower())
    G_reader_settings:delSetting("pageturn_udp_counter")
    resetAuthState()
    logger.info("PageTurn: paired with", host)
    self:reply("ok: paired", host, port)
end

-- Every other command has the phone as client. Selection jumps invert that, so
-- `listen <port>` teaches the plugin where the phone's read-along session can
-- be reached. The address comes from the datagram itself, so it cannot be
-- spoofed by the payload; only the port is taken from the argument and it is
-- range-checked. One peer, replaced by the next session: the listener only
-- exists while Read along is open.
function PageTurn:registerListener(rest, host)
    local port = tonumber(tostring(rest or ""):match("^%s*(%d+)%s*$"))
    if not port or port < 1 or port > 65535 then
        return false, "listen needs a port"
    end
    if type(host) ~= "string" or host == "" then
        return false, "listen needs a sender address"
    end
    shared.peer = { host = host, port = port }
    logger.info("PageTurn: selection listener registered at", host, port)
    return true, "listening"
end

-- Returns payload, error-reply, signed. Callers must not dispatch on the raw
-- text: the payload is the only command that the MAC vouched for.
function PageTurn:authenticate(text, host)
    local key = authKey()
    local envelope, malformed = Udauth.parse_envelope(text)
    if envelope then
        if not key then
            logger.warn("PageTurn: signed command but no key is stored from", host)
            return nil, "error: not paired"
        end
        local expected = Udauth.mac_hex(key, envelope.counter, envelope.payload)
        if not Udauth.secure_equal(expected, envelope.mac) then
            logger.warn("PageTurn: auth failed from", host, "counter", envelope.counter)
            return nil, "error: auth failed"
        end
        if not shared.counterWindow then
            shared.counterWindow = Udauth.new_counter_window(COUNTER_WINDOW)
        end
        counterBase()
        local fresh, highest = Udauth.accept_counter(
            shared.counterWindow, host, envelope.counter, shared.counterStart)
        if not fresh then
            logger.warn("PageTurn: replay rejected from", host, "counter", envelope.counter)
            return nil, "error: auth replay"
        end
        if highest > counterBase() then
            shared.counterBase = highest
            if highest - shared.counterPersisted >= COUNTER_PERSIST_DELTA then
                G_reader_settings:saveSetting("pageturn_udp_counter", highest)
                shared.counterPersisted = highest
            end
        end
        return envelope.payload, nil, true
    end
    if malformed then
        -- A packet that claims to be pt1 but does not parse must never fall
        -- through and be treated as a plain command.
        logger.warn("PageTurn: malformed signed command from", host)
        return nil, "error: auth malformed"
    end
    if key then
        if strictEnabled() then
            logger.warn("PageTurn: unsigned command rejected (strict) from", host)
            return nil, "error: auth required"
        end
        logger.warn("PageTurn: unsigned command honoured (strict off) from", host)
    end
    return text, nil, false
end

function PageTurn:start()
    if shared.running then
        return
    end
    local udp = socket.udp4()
    if not udp then
        UIManager:show(InfoMessage:new{ text = _("PageTurn: could not create UDP socket") })
        return
    end
    local ok, err = udp:setsockname("*", self.port)
    if not ok then
        udp:close()
        -- The reader instance may race the file manager for the port; that is
        -- expected and harmless because the winner keeps serving.
        logger.info("PageTurn: bind skipped", err)
        return
    end
    udp:settimeout(0)
    shared.udp = udp
    shared.running = true
    shared.owner = self
    UIManager:scheduleIn(POLL_INTERVAL, pollTick)
    logger.info("PageTurn: listening on UDP", self.port)
end

function PageTurn:stop()
    if shared.owner ~= self then
        return
    end
    shared.running = false
    UIManager:unschedule(pollTick)
    if shared.udp then
        shared.udp:close()
        shared.udp = nil
    end
    shared.owner = nil
    flushCounter()
    logger.info("PageTurn: stopped")
end

pollTick = function()
    local ok, err = pcall(function()
        local owner = shared.owner
        if not shared.running or not shared.udp or not owner then
            return
        end
        while true do
            local data, host, port = shared.udp:receivefrom()
            if not data then
                break
            end
            local handled, herr = pcall(function()
                owner:handleCommand(data, host, port)
            end)
            if not handled then
                logger.warn("PageTurn: command failed", herr)
            end
        end
    end)
    if not ok then
        logger.warn("PageTurn: poll failed", err)
    end
    -- Single scheduling point, re-checked after every tick: the owner can go
    -- away between ticks and that must stop the loop, not crash it.
    if shared.running and shared.udp and shared.owner then
        UIManager:scheduleIn(POLL_INTERVAL, pollTick)
    end
end

function PageTurn:reply(message, host, port)
    if not (host and port and shared.udp) then
        return
    end
    local text = tostring(message or "")
    -- A reply larger than the path allows fails to send, and the client then
    -- sees silence instead of the error it was owed.
    if #text > 60000 then
        text = text:sub(1, 60000) .. "..."
    end
    local ok, err = pcall(shared.udp.sendto, shared.udp, text, host, port)
    if not ok then
        logger.warn("PageTurn: reply failed", err)
    end
end

-- ---------------------------------------------------------------- reading

function PageTurn:readingState()
    local state = {
        in_book = false,
        book = "",
        page = 0,
        pages = 0,
        percent = 0,
    }
    local reader = getReader()
    if not (reader and reader.document) then
        return state
    end
    state.in_book = true
    state.book = try(function() return reader.document.file end, "") or ""
    state.page = try(function() return reader:getCurrentPage() end, 0) or 0
    state.pages = try(function() return reader.document:getPageCount() end, 0) or 0
    if state.pages > 0 then
        state.percent = math.floor(state.page * 100 / state.pages)
    end
    return state
end

-- KOReader's idle timers (AutoSuspend above all) advance on evdev input only.
-- A page turn arrives on a UDP socket, so nothing tells the reader the user is
-- still there and the device suspends mid-book. Firing InputEvent through the
-- event hook is exactly how KOReader itself reports non-touch activity:
-- UIManager:handleInput dispatches it before every real batch of events
-- ("some plugins (*cough* AutoSuspend *cough*) rely on it"), and its own
-- httpinspector returns Event:new("InputEvent") for the same reason, spelled
-- out as "reset any standby/suspend timer".
--
-- Subscribers only refresh timestamps (AutoSuspend, AutoDim, AutoTurn), so
-- this is side-effect free for the UI: it does not move the page or open
-- anything.
local function hasInputHook()
    local hook = UIManager.event_hook
    return type(hook) == "table" and type(hook.execute) == "function"
end

local function notifyUserActivity()
    if not hasInputHook() then
        return false
    end
    local hook = UIManager.event_hook
    local ok, err = pcall(hook.execute, hook, "InputEvent")
    if not ok then
        logger.warn("PageTurn: InputEvent hook failed", err)
        return false
    end
    return true
end

-- Text of the page currently on screen, plus the xpointers of its visible span.
--
-- Document:getPageText(pageno) is the PDF/DjVu path: it opens a page tile and
-- returns nothing for a crengine EPUB. A rolling document exposes text through
-- a screen-space selection instead, which is also exactly what we want to
-- compare against: the words the reader is looking at, not the words the file
-- contains somewhere.
function PageTurn:pageTextJson()
    local reader = getReader()
    if not (reader and reader.document) then
        return nil, "no document"
    end
    local document = reader.document
    local state = self:readingState()

    local text = nil
    local from, to = "", ""

    -- Preferred: the span between this page's start xpointer and the next one.
    -- That is the document's own idea of where the page begins and ends, so it
    -- does not depend on screen geometry or on how much of the view a header or
    -- footer occupies. No third argument: for xpointers the third parameter is
    -- draw_selection (the opposite polarity of getTextFromPositions).
    if document.getPageXPointer and document.getTextFromXPointers then
        local ok, result = pcall(function()
            local before = document:getPageXPointer(state.page)
            local after = document:getPageXPointer(state.page + 1)
            if not (before and after) then
                return nil
            end
            return {
                text = document:getTextFromXPointers(before, after),
                from = before,
                to = after,
            }
        end)
        if ok and result then
            text, from, to = result.text, result.from, result.to
        end
    end

    -- Fallback, and the only way to read the last page (it has no "next page
    -- start"): select the visible rectangle. getPageText() is NOT usable here,
    -- it is the PDF/DjVu tile path and returns nothing for a crengine EPUB.
    if text == nil then
        local view = reader.view
        local area = view and (view.dimen or view.dim)
        if not (area and document.getTextFromPositions) then
            return nil, "text api missing"
        end
        local selected = try(function()
            -- true = do not draw the selection: this is a read, not a highlight.
            return document:getTextFromPositions({ x = 0, y = 0 }, { x = area.w, y = area.h }, true)
        end, nil)
        if not selected then
            return nil, "text selection failed"
        end
        text = selected.text or ""
        from = selected.pos0 or ""
        to = selected.pos1 or ""
    end

    return string.format(
        '{"page":%d,"pages":%d,"chars":%d,"pos0":%s,"pos1":%s,"text":%s}',
        state.page, state.pages, #text, jsonStr(from), jsonStr(to), jsonStr(text))
end

-- Page turns used to live in a document-only plugin, where self.ui was the
-- reader. As a global plugin the reader has to be resolved explicitly.
function PageTurn:turn(delta, host, port)
    local reader = getReader()
    if not (reader and reader.document) then
        self:reply("error: no document", host, port)
        return
    end
    local ok, err = pcall(function()
        reader:handleEvent(Event:new("GotoViewRel", delta))
    end)
    if ok then
        -- A turn that happened is user activity, same as a tap. Only a
        -- successful turn counts: a failed one is not evidence of a reader.
        notifyUserActivity()
        self:reply("ok", host, port)
    else
        self:reply("error: " .. tostring(err), host, port)
    end
end

-- ------------------------------------------------------- selection jumps

-- Selected text arrives with the device's line breaks and indentation; the app
-- and the JSON both want one line.
local function cleanSelection(text)
    if type(text) ~= "string" then
        return ""
    end
    return (text:gsub("%s+", " "):gsub("^%s+", ""):gsub("%s+$", ""))
end

-- Whitespace does not make a selection distinctive, so the short/long decision
-- counts letters, not bytes.
local function selectionLength(text)
    return #(text:gsub("%s+", ""))
end

-- A short selection is not unique: "said he" appears on most pages. KOReader's
-- crengine can widen the XPointers to the sentence, which is both what the
-- reader meant and long enough to locate. PDFs have no sentence API, so the
-- selection goes out as it is and the app's confidence floor decides.
function PageTurn:expandSelection(this, pos0, pos1, text)
    if selectionLength(text) >= SHORT_SELECTION then
        return text, pos0, pos1
    end
    -- ReaderHighlight carries the document in current builds; the ui fallback
    -- covers a build where it does not.
    local document = this.document or (this.ui and this.ui.document)
    if not (document and document.extendXPointersToSentenceSegment) then
        return text, pos0, pos1
    end
    if not (this.ui and this.ui.rolling) then
        return text, pos0, pos1
    end
    local ok, extended = pcall(document.extendXPointersToSentenceSegment,
        document, pos0, pos1)
    if ok and type(extended) == "table" then
        local wide = cleanSelection(extended.text)
        if wide ~= "" then
            return wide, extended.pos0 or pos0, extended.pos1 or pos1
        end
    end
    return text, pos0, pos1
end

-- The page the selection starts on. The XPointer is the precise answer; the
-- visible page is the fallback for a non-crengine document.
function PageTurn:selectionPage(this, pos0)
    local document = this.document or (this.ui and this.ui.document)
    if document and document.getPageFromXPointer and pos0 ~= "" then
        local page = try(function() return document:getPageFromXPointer(pos0) end, nil)
        if type(page) == "number" and page > 0 then
            return page
        end
    end
    local ui = this.ui
    if ui and ui.getCurrentPage then
        local page = try(function() return ui:getCurrentPage() end, nil)
        if type(page) == "number" and page > 0 then
            return page
        end
    end
    return 0
end

-- Outgoing pushes are their own counter stream: the app's window verifies them
-- exactly as the plugin verifies incoming commands.
local function nextPushCounter()
    if shared.pushCounter == nil then
        shared.pushCounter = tonumber(
            G_reader_settings:readSetting("pageturn_udp_push_counter")) or 0
    end
    shared.pushCounter = shared.pushCounter + 1
    -- Persisted every time: a selection tap is rare enough that flash wear is
    -- not a concern, and a reused counter after a restart would be dropped as a
    -- replay by the phone.
    G_reader_settings:saveSetting("pageturn_udp_push_counter", shared.pushCounter)
    return shared.pushCounter
end

-- One datagram, no retry. A lost push is one more gesture or tap away, and a
-- retry would need an acknowledgement the app does not send.
function PageTurn:pushToPhone(payload, what, no_peer_text)
    local peer = shared.peer
    if not (peer and shared.udp) then
        logger.info("PageTurn: " .. what .. " not sent; no phone registered")
        notify(no_peer_text)
        return false
    end
    local key = authKey()
    local wire = payload
    if key then
        wire = Udauth.format(key, nextPushCounter(), payload)
    end
    local ok, sent, err = pcall(shared.udp.sendto, shared.udp, wire, peer.host, peer.port)
    if not ok or not sent then
        logger.warn("PageTurn: " .. what .. " push failed", err or sent)
        notify(_("Could not reach the phone. Is Read along still open?"))
        return false
    end
    logger.info("PageTurn: " .. what .. " pushed to", peer.host, peer.port,
        key and "signed" or "plain")
    return true
end

function PageTurn:pushSeek(payload)
    return self:pushToPhone(payload, "selection",
        _("The phone has not registered for jumps yet. "
            .. "Open Read along on the phone, then try again."))
end

function PageTurn:pushMedia(action)
    if action ~= "play" and action ~= "pause" then
        return false
    end
    return self:pushToPhone("media " .. action, "phone playback",
        _("The phone has not registered for controls yet. "
            .. "Open Read along on the phone, then try again."))
end

function PageTurn:onPageTurnPhonePlay()
    self:pushMedia("play")
    return true
end

function PageTurn:onPageTurnPhonePause()
    self:pushMedia("pause")
    return true
end

function PageTurn:startFromSelection(this)
    local reader = getReader()
    if not (reader and reader.document) then
        notify(_("Open a book first."))
        return
    end
    local selection = this and this.selected_text
    if not (selection and type(selection.text) == "string") then
        notify(_("Select some text first."))
        return
    end
    local text = cleanSelection(selection.text)
    if text == "" then
        notify(_("Select some text first."))
        return
    end
    local pos0 = selection.pos0 or ""
    local pos1 = selection.pos1 or ""
    text, pos0, pos1 = self:expandSelection(this, pos0, pos1, text)
    local page = self:selectionPage(this, pos0)
    local payload = string.format(
        'seek {"page":%d,"pos0":%s,"pos1":%s,"text":%s}',
        page, jsonStr(pos0), jsonStr(pos1), jsonStr(text))
    if self:pushSeek(payload) then
        -- The selection has been used, so close the dialog rather than leaving
        -- it over the page, exactly as QR Clipboard does.
        if this.onClose then
            pcall(this.onClose, this, true)
        end
    end
end

-- ---------------------------------------------------------------- commands

function PageTurn:statusJson()
    local state = self:readingState()
    local title = documentTitle(getReader())
    local battery = -1
    local charging = false
    local light = -1
    local screen = ""
    local device = getDevice()
    if device then
        -- BasePowerD:getCapacity() caches the hardware read for 60 s, so a slow
        -- heartbeat does not touch the battery gauge on every request.
        battery = try(function() return device:getPowerDevice():getCapacity() end, -1) or -1
        charging = try(function()
            local power = device:getPowerDevice()
            -- A full battery on the charger is still external power, which is
            -- what a reader means by "charging" and what a charger indicator
            -- shows.
            return (power:isCharging() or power:isCharged()) and true or false
        end, false) and true or false
        light = try(function()
            if device:hasFrontlight() then
                return device:getPowerDevice():getIntensity()
            end
            return -1
        end, -1) or -1
        -- Device.screen_saver_mode is KOReader's awake/asleep flag: the generic
        -- device defaults it to false, Screensaver:show()/close() set it, and
        -- Kindle:intoScreenSaver()/outofScreenSaver() set it for the native
        -- path. It is only observable until the device suspends; after that
        -- the listener is suspended too and nothing answers.
        local saver = try(function() return device.screen_saver_mode end, nil)
        if saver ~= nil then
            screen = saver and "sleeping" or "awake"
        end
    end
    return string.format(
        '{"in_book":%s,"book":%s,"title":%s,"page":%d,"pages":%d,"percent":%d,' ..
        '"battery":%d,"charging":%s,"light":%d,"screen":%s,"version":%s}',
        tostring(state.in_book), jsonStr(state.book), jsonStr(title),
        state.page, state.pages, state.percent, battery, tostring(charging),
        light, jsonStr(screen), jsonStr(PLUGIN_VERSION))
end

function PageTurn:listJson()
    local parts = {}
    local ok, history = pcall(require, "readhistory")
    if ok and history then
        local entries = history.hist
        if type(entries) ~= "table" and history.getHist then
            entries = try(function() return history:getHist() end, nil)
        end
        if type(entries) == "table" then
            for i = 1, math.min(#entries, MAX_HISTORY) do
                local entry = entries[i]
                if type(entry) == "table" and entry.file then
                    local name = entry.file:match("([^/]+)$") or entry.file
                    parts[#parts + 1] = string.format(
                        '{"name":%s,"file":%s}', jsonStr(name), jsonStr(entry.file))
                end
            end
        end
    end
    return "[" .. table.concat(parts, ",") .. "]"
end

-- KOReader ships its own lfs binding and uses it for the file browser. Shelling
-- out to `find` is wrong here: it blocks the UI thread and io.popen does not
-- reliably work inside a plugin, which is why the first `ls` raised instead of
-- replying.
local lfsModule = nil
local function getLfs()
    if lfsModule ~= nil then
        return lfsModule or nil
    end
    local ok, module = pcall(require, "libs/libkoreader-lfs")
    if not ok then
        ok, module = pcall(require, "lfs")
    end
    lfsModule = (ok and module) or false
    return lfsModule or nil
end

-- lfs exposes the same call as both attr() and attributes() depending on
-- version, and the bundled binding may omit one. Calling a nil function here
-- raised, the pcall in the poll loop swallowed it, and the client saw silence
-- instead of an error.
--
-- Asking for "mode" only is deliberate: on the Kindle's userstore each stat
-- costs tens of milliseconds, and statting every entry in a library-sized tree
-- turned `ls` into a 45-second call.
local function safeMode(lfs, path)
    local fn = lfs.attr or lfs.attributes
    if type(fn) ~= "function" then
        return nil
    end
    local ok, mode = pcall(fn, path, "mode")
    if ok then
        return mode
    end
    return nil
end

-- Reports which lfs calls the bundled binding actually exposes.
local function lfsApiName()
    local lfs = getLfs()
    if not lfs then
        return "none"
    end
    local parts = {}
    parts[#parts + 1] = type(lfs.dir) == "function" and "dir" or "no-dir"
    if type(lfs.attr) == "function" then
        parts[#parts + 1] = "attr"
    end
    if type(lfs.attributes) == "function" then
        parts[#parts + 1] = "attributes"
    end
    return table.concat(parts, "+")
end

local MAX_DEPTH = 4

function PageTurn:walkDocuments(root, limit)
    local out = {}
    local lfs = getLfs()
    if not lfs then
        return out, "no filesystem api"
    end
    if type(lfs.dir) ~= "function" then
        return out, "filesystem api has no dir()"
    end
    -- Iterative walk with an explicit stack, so deep trees stay off the Lua
    -- call stack and depth can be bounded.
    local stack = { { path = root, depth = 0 } }
    while #stack > 0 and #out < limit do
        local item = table.remove(stack)
        local dir, depth = item.path, item.depth
        local ok, iter, dir_obj = pcall(lfs.dir, dir)
        if ok and type(iter) == "function" then
            for entry in iter, dir_obj do
                if entry ~= "." and entry ~= ".." then
                    local path = dir .. "/" .. entry
                    local ext = path:match("%.([%w]+)$")
                    if ext then
                        -- A known extension classifies the entry. Anything else
                        -- (covers, .sdr sidecars) is skipped without a stat,
                        -- which is what keeps this fast.
                        if EBOOK_EXTENSIONS[ext:lower()] then
                            out[#out + 1] = { name = entry, file = path }
                            if #out >= limit then
                                break
                            end
                        end
                    elseif depth < MAX_DEPTH then
                        -- No extension: the only case that can be a directory,
                        -- so the only case worth a stat.
                        if safeMode(lfs, path) == "directory" then
                            stack[#stack + 1] = { path = path, depth = depth + 1 }
                        end
                    end
                end
            end
        end
    end
    return out
end

-- Walks the documents tree rather than reading history: history only knows what
-- was opened, which is exactly the wrong set for "what is installed".
-- Always returns a reason on failure so the caller can reply instead of
-- leaving the client waiting.
function PageTurn:listDocuments(root, limit)
    if type(root) ~= "string" or root == "" then
        root = DOCUMENTS_ROOT
    end
    if root:sub(1, 7) ~= "/mnt/us" then
        return nil, "path outside /mnt/us"
    end
    local ok, out, err = pcall(function()
        return self:walkDocuments(root, limit)
    end)
    if not ok then
        return nil, "walk raised: " .. tostring(out)
    end
    return out, err
end

function PageTurn:diagJson()
    local ui = self.ui
    local reader = getReader()
    local has_history = pcall(require, "readhistory")
    local device = getDevice()
    local has_frontlight = false
    local intensity = "nil"
    if device then
        has_frontlight = try(function() return device:hasFrontlight() end, false) and true or false
        intensity = tostring(try(function()
            return device:getPowerDevice():getIntensity()
        end, "nil"))
    end
    -- The inputs AutoSuspend actually consults before it suspends. Without
    -- these, "it did not sleep when it should have" is unanswerable from a
    -- distance: a charging device, a paused auto-suspend, or no subscriber on
    -- the hook all produce the same symptom.
    local can_suspend = false
    local charging = false
    if device then
        can_suspend = try(function() return device:canSuspend() end, false) and true or false
        charging = try(function()
            local power = device:getPowerDevice()
            return power:isCharging() and not power:isCharged()
        end, false) and true or false
    end
    local share = try(function() return require("pluginshare") end, nil)
    local pause_auto_suspend = (share and share.pause_auto_suspend == true)
    local keepalive = (share and share.keepalive == true)
    local subscribers = 0
    if hasInputHook() and type(UIManager.event_hook.InputEvent) == "table" then
        subscribers = #UIManager.event_hook.InputEvent
    end
    local suspend_timeout = tonumber(try(function()
        return G_reader_settings:readSetting("auto_suspend_timeout_seconds")
    end, -1)) or -1
    return string.format(
        '{"version":%s,"ui":%s,"ui_name":%s,"ui_openFile":%s,"ui_switchDocument":%s,' ..
        '"reader_instance":%s,"reader_switchDocument":%s,"readhistory":%s,' ..
        '"input_hook":%s,"input_hook_subs":%d,"can_suspend":%s,"charging":%s,' ..
        '"suspend_timeout":%d,"pause_auto_suspend":%s,"keepalive":%s,' ..
        '"has_frontlight":%s,"intensity":%s,"lfs":%s,' ..
        '"auth":%s,"strict":%s,"auth_counter":%.0f}',
        jsonStr(PLUGIN_VERSION),
        jsonStr(ui and "yes" or "no"),
        jsonStr(ui and ui.name or ""),
        tostring(ui and ui.openFile ~= nil),
        tostring(ui and ui.switchDocument ~= nil),
        tostring(reader ~= nil),
        tostring(reader ~= nil and reader.switchDocument ~= nil),
        tostring(has_history),
        tostring(hasInputHook()),
        subscribers,
        tostring(can_suspend),
        tostring(charging),
        suspend_timeout,
        tostring(pause_auto_suspend),
        tostring(keepalive),
        tostring(has_frontlight),
        intensity == "nil" and "null" or jsonStr(intensity),
        jsonStr(lfsApiName()),
        jsonStr(authKeyHex() and "paired" or "unpaired"),
        tostring(strictEnabled()),
        counterBase())
end

-- Tries the reader first, then the file manager. Returns ok plus the name of
-- the API that worked, so failures can be diagnosed from the reply alone.
function PageTurn:openBook(path)
    if type(path) ~= "string" or path == "" then
        return false, "empty path"
    end
    local reader = getReader()
    if reader and reader.document and reader.switchDocument then
        local ok, err = pcall(function() reader:switchDocument(path) end)
        if ok then
            return true, "switchDocument"
        end
        return false, tostring(err)
    end
    local ui = self.ui
    if ui and ui.openFile then
        local ok, err = pcall(function() ui:openFile(path) end)
        if ok then
            return true, "openFile"
        end
        return false, tostring(err)
    end
    if ui and ui.switchDocument then
        local ok, err = pcall(function() ui:switchDocument(path) end)
        if ok then
            return true, "switchDocument(ui)"
        end
        return false, tostring(err)
    end
    return false, "no open api"
end

-- ------------------------------------------------------- progress / files

-- Reading progress lives in KOReader's sidecar, not in CWA: OPDS publishes no
-- per-book progress at all. For "X.epub" the sidecar is "X.sdr/metadata.epub.lua"
-- and holds ["percent_finished"].
local function sidecarPercent(path)
    local ext = path:match("%.([%w]+)$")
    if not ext then
        return nil, false
    end
    local dir = path:gsub("%.[%w]+$", "") .. ".sdr"
    local meta = dir .. "/metadata." .. ext:lower() .. ".lua"
    local file = io.open(meta, "r")
    if not file then
        return nil, false
    end
    local text = file:read("*a")
    file:close()
    if not text then
        return nil, false
    end
    local value = text:match('%["percent_finished"%]%s*=%s*([%d%.]+)')
    local fraction = value and tonumber(value) or nil
    -- KOReader flags a finished book either by summary status or by reaching
    -- the end; treat both as read.
    local status = text:match('%["status"%]%s*=%s*"([%w_]+)"')
    local finished = (status == "complete") or (fraction ~= nil and fraction >= 0.99)
    if fraction == nil and not finished then
        return nil, false
    end
    return fraction or 1, finished
end

function PageTurn:progressJson(limit)
    local books, err = self:listDocuments(DOCUMENTS_ROOT, limit)
    if not books then
        return nil, err
    end
    local parts = {}
    for _, book in ipairs(books) do
        local fraction, finished = sidecarPercent(book.file)
        if fraction then
            parts[#parts + 1] = string.format(
                '{"name":%s,"file":%s,"percent":%d,"finished":%s}',
                jsonStr(book.name), jsonStr(book.file),
                math.floor(fraction * 100 + 0.5), tostring(finished))
        end
    end
    return "[" .. table.concat(parts, ",") .. "]"
end

-- Recursively removes a sidecar directory: KOReader stores caches and settings
-- in subdirectories inside it, so a flat loop leaves debris behind.
local function removeTree(path)
    local lfs = getLfs()
    if not lfs then
        return false
    end
    local ok, iter, dir_obj = pcall(lfs.dir, path)
    if ok and type(iter) == "function" then
        for entry in iter, dir_obj do
            if entry ~= "." and entry ~= ".." then
                local child = path .. "/" .. entry
                if safeMode(lfs, child) == "directory" then
                    removeTree(child)
                else
                    os.remove(child)
                end
            end
        end
    end
    return lfs.rmdir(path)
end

local function removeSidecar(bookPath)
    local lfs = getLfs()
    if not lfs then
        return false
    end
    local dir = bookPath:gsub("%.[%w]+$", "") .. ".sdr"
    if safeMode(lfs, dir) ~= "directory" then
        return false
    end
    return removeTree(dir)
end

-- Deleting the book wipes its sidecar as well. A re-download then RESUMES
-- where the book left off rather than starting at page one: CWA is the progress
-- authority (D1) and keys progress on a content-derived hash, so the same file
-- reattaches the existing row. That is intended (D2) - deleting frees space, it
-- does not forget.
function PageTurn:removeBook(path)
    if type(path) ~= "string" or path == "" then
        return false, "empty path"
    end
    if path:sub(1, 17) ~= "/mnt/us/documents" then
        return false, "path outside /mnt/us/documents"
    end
    local ext = path:match("%.([%w]+)$")
    if not ext or not EBOOK_EXTENSIONS[ext:lower()] then
        return false, "not an ebook"
    end
    local ok, err = os.remove(path)
    if not ok then
        return false, tostring(err)
    end
    local wiped = removeSidecar(path)
    return true, wiped and "removed with sidecar" or "removed, no sidecar"
end

local B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
local function base64(data)
    return ((data:gsub(".", function(x)
        local r, b = "", x:byte()
        for i = 8, 1, -1 do
            r = r .. (b % 2 ^ i - b % 2 ^ (i - 1) > 0 and "1" or "0")
        end
        return r
    end) .. "0000"):gsub("%d%d%d?%d?%d?%d?", function(x)
        if #x < 6 then return "" end
        local c = 0
        for i = 1, 6 do
            c = c + (x:sub(i, i) == "1" and 2 ^ (6 - i) or 0)
        end
        return B64:sub(c + 1, c + 1)
    end) .. ({ "", "==", "=" })[#data % 3 + 1])
end

-- LuaSocket's socket.http cannot speak HTTPS; that needs ssl.https. Picking the
-- wrong one fails at request time, not at load time.
local function httpClientFor(url)
    if url:match("^https://") then
        local ok, module = pcall(require, "ssl.https")
        if ok then
            return module
        end
        return nil, "ssl.https unavailable"
    end
    local ok, module = pcall(require, "socket.http")
    if ok then
        return module
    end
    return nil, "socket.http unavailable"
end

-- A failed request can hand back an entire body as its error value. Replying
-- with that overflows the datagram, the send raises, and the client sees
-- silence instead of the error it was owed.
local function clip(value, limit)
    local text = tostring(value or "")
    if #text > (limit or 100) then
        return text:sub(1, limit or 100) .. "..."
    end
    return text
end

-- Canonical naming: both PageTurn and KOReader's OPDS plugin write into
-- /documents/Calibre/, so they must agree on the file name or the same book
-- lands twice with two sidecars. The server's name wins; a caller-supplied name
-- is only a fallback for servers that send no Content-Disposition.
local function dispositionFilename(headers)
    if type(headers) ~= "table" then
        return nil
    end
    local raw = headers["content-disposition"] or headers["Content-Disposition"]
    if type(raw) ~= "string" then
        return nil
    end
    -- RFC 5987 form first: filename*=UTF-8''name%20with%20escapes
    local encoded = raw:match("filename%*=%s*[Uu][Tt][Ff]%-8''([^;]+)")
    if encoded then
        return (encoded:gsub("%%(%x%x)", function(hex)
            return string.char(tonumber(hex, 16))
        end))
    end
    local plain = raw:match('filename%s*=%s*"([^"]+)"') or raw:match("filename%s*=%s*([^;]+)")
    if plain then
        return plain:gsub("^%s+", ""):gsub("%s+$", "")
    end
    return nil
end

local function safeFilename(name)
    if type(name) ~= "string" or name == "" then
        return nil
    end
    name = name:match("([^/\\]+)$") or name
    local ext = name:match("%.([%w]+)$")
    if not ext or not EBOOK_EXTENSIONS[ext:lower()] then
        return nil
    end
    return name
end

-- OPDS catalog credentials live in KOReader's settings/opds.lua. Reading them
-- on the device lets a BookOrbit download use the BookOrbit OPDS account
-- without sending a password over UDP from the phone.
local function opdsServers()
    local okData, data = pcall(require, "datastorage")
    if not okData or not data then
        return {}
    end
    local okDir, dir = pcall(function() return data:getSettingsDir() end)
    if not okDir or type(dir) ~= "string" or dir == "" then
        return {}
    end
    local chunk = loadfile(dir .. "/opds.lua")
    if not chunk then
        return {}
    end
    local ok, parsed = pcall(chunk)
    if not ok or type(parsed) ~= "table" or type(parsed["servers"]) ~= "table" then
        return {}
    end
    return parsed["servers"]
end

local function urlHasPrefix(url, base)
    if type(url) ~= "string" or type(base) ~= "string" then
        return false
    end
    base = base:gsub("/+$", "")
    if base == "" then
        return false
    end
    return url == base or url:sub(1, #base + 1) == base .. "/"
end

local function originOf(url)
    return tostring(url or ""):match("^(https?://[^/]+)")
end

-- Basic credentials for one download URL: a matching OPDS catalog entry first
-- (BookOrbit), then cwasync's CWA server. Nothing is sent over the wire; the
-- phone only passes the URL and fallback filename over UDP.
function PageTurn:credentialsFor(url)
    for _, server in ipairs(opdsServers()) do
        if type(server) == "table"
                and type(server.url) == "string"
                and type(server.username) == "string" and server.username ~= ""
                and type(server.password) == "string" and server.password ~= ""
                and urlHasPrefix(url, server.url) then
            return server.username, server.password
        end
    end
    local sync = G_reader_settings:readSetting("cwasync") or {}
    if sync.username and sync.password then
        local server = sync.server
        if type(server) ~= "string" or server == ""
                or originOf(url) == originOf(server) then
            return sync.username, sync.password
        end
    end
    return nil, nil
end

-- The Kindle pulls from the library server itself: one hop, no multi-megabyte
-- relay through the phone. Credentials stay on the device so no password is
-- ever sent over the wire.
function PageTurn:fetchBook(argument)
    local url, filename = argument:match("^(.-)|(.+)$")
    if not url or not filename then
        return false, "expected url|filename"
    end
    if not url:match("^https?://") then
        return false, "url must be http(s)"
    end
    if filename:match("[/\\]") then
        return false, "filename must not contain a path"
    end
    local username, password = self:credentialsFor(url)
    if not username then
        return false, "no credentials for " .. clip(originOf(url), 60)
    end
    local client, clientErr = httpClientFor(url)
    if not client then
        return false, clientErr
    end
    local auth = "Basic " .. base64(username .. ":" .. password)

    local dest = DOCUMENTS_ROOT .. "/Calibre/" .. filename
    local part = dest .. ".part"

    -- CWA answers with the EPUB directly (200, Content-Disposition), not a 302.
    -- Its string-return mode came back empty through LuaSec, so the body is
    -- streamed into a file instead. The sink must NOT close the handle:
    -- ltn12.sink.file closes it, and the later close then raised "attempt to use
    -- a closed file" inside the pcall, which is why earlier builds replied
    -- nothing at all.
    local handle = io.open(part, "wb")
    if not handle then
        return false, "cannot write " .. part
    end
    local function file_sink(chunk)
        if chunk then
            handle:write(chunk)
        end
        return 1
    end

    logger.info("PageTurn: fetch", url)
    local ok, _, code, headers = pcall(client.request, {
        url = url,
        sink = file_sink,
        headers = { ["Authorization"] = auth },
        redirect = false,
        timeout = 90,
    })
    handle:close()
    if not ok then
        os.remove(part)
        return false, "request failed: " .. clip(code, 90)
    end
    if tonumber(code) ~= 200 then
        os.remove(part)
        return false, "HTTP " .. clip(code, 40)
    end

    local serverName = safeFilename(dispositionFilename(headers))
    local finalName = serverName or filename
    local finalDest = DOCUMENTS_ROOT .. "/Calibre/" .. finalName
    local finalPart = finalDest .. ".part"
    if finalPart ~= part then
        os.rename(part, finalPart)
    end
    os.remove(finalDest)
    local moved = os.rename(finalPart, finalDest)
    if not moved then
        os.remove(finalPart)
        return false, "could not move into place"
    end
    return true, "saved " .. finalName
end

-- ---------------------------------------------------- screenshots / share

-- KOReader resolves screenshots in frontend/ui/widget/screenshoter.lua:
-- G_reader_settings["screenshot_dir"] when set (it trims a trailing slash),
-- otherwise DataStorage:getFullDataDir() .. "/screenshots". The screenshoter
-- also calls util.makePath on the configured value, which creates it; a read
-- command must not create directories, so a stale configured path simply lists
-- as empty here instead of being repaired.
local DataStorage = nil
local function getDataStorage()
    if DataStorage ~= nil then
        return DataStorage or nil
    end
    local ok, module = pcall(require, "datastorage")
    DataStorage = (ok and module) or false
    return DataStorage or nil
end

function PageTurn:screenshotDir()
    local configured = G_reader_settings:readSetting("screenshot_dir")
    if type(configured) == "string" and configured ~= "" then
        return (configured:gsub("/+$", ""))
    end
    local data = getDataStorage()
    local full = data and try(function() return data:getFullDataDir() end, nil)
    if type(full) ~= "string" or full == "" then
        full = DEFAULT_DATA_DIR
    end
    return (full:gsub("/+$", "")) .. "/screenshots"
end

-- Mirrors the receiver's rule (ops/shots/receiver.py): one path segment, a
-- .png extension, the same character set both sides accept. Anything else is
-- refused rather than silently renamed, so a typo cannot upload the wrong file.
local function safeShotName(name)
    if type(name) ~= "string" then
        return nil
    end
    name = name:gsub("^%s+", ""):gsub("%s+$", "")
    if name == "" or name == "." or name == ".." then
        return nil
    end
    if name:find("[/\\]") then
        return nil
    end
    if name:match("^%.") then
        return nil
    end
    if not name:lower():match("%.png$") then
        return nil
    end
    if name:find("[^%w%._%(%)%- ]") then
        return nil
    end
    if #name > 180 then
        return nil
    end
    return name
end

-- Newest first. Every screenshot is statted, which is acceptable here: this is
-- one flat directory, not the library tree where statting every entry made `ls`
-- take 45 seconds.
function PageTurn:screenshots(limit)
    local dir = self:screenshotDir()
    local lfs = getLfs()
    if not lfs or type(lfs.dir) ~= "function" then
        return nil, "no filesystem api"
    end
    local ok, iter, dir_obj = pcall(lfs.dir, dir)
    if not ok or type(iter) ~= "function" then
        return nil, "cannot read " .. dir
    end
    local stat = lfs.attr or lfs.attributes
    local out = {}
    for entry in iter, dir_obj do
        local name = safeShotName(entry)
        if name then
            local path = dir .. "/" .. name
            local bytes = 0
            local modified = 0
            if type(stat) == "function" then
                local statOk, attrs = pcall(stat, path)
                if statOk and type(attrs) == "table" then
                    bytes = tonumber(attrs.size) or 0
                    modified = tonumber(attrs.modification) or 0
                end
            end
            out[#out + 1] = { name = name, bytes = bytes, modified = modified }
            if #out >= (limit or MAX_SCREENSHOTS) then
                break
            end
        end
    end
    table.sort(out, function(a, b)
        if a.modified ~= b.modified then
            return a.modified > b.modified
        end
        return a.name > b.name
    end)
    return out
end

function PageTurn:shotsJson()
    local shots, err = self:screenshots()
    if not shots then
        return nil, err
    end
    local parts = {}
    for _, shot in ipairs(shots) do
        parts[#parts + 1] = string.format(
            '{"name":%s,"bytes":%d}', jsonStr(shot.name), shot.bytes)
    end
    return "[" .. table.concat(parts, ",") .. "]"
end

local function shareUrl(base)
    local url = tostring(base or ""):gsub("^%s+", ""):gsub("%s+$", "")
    url = url:gsub("/+$", "")
    if url:match("/shots$") then
        return url .. "/"
    end
    return url .. "/shots/"
end

-- The token is a shared secret in G_reader_settings, not a Cloudflare Access
-- service token: the plugin has no Access credentials and putting one on the
-- device would open the whole /ingest tree. Reads of /shots are public; only
-- writes need this token. See docs/protocol.md.
function PageTurn:shareShot(argument)
    local wanted = tostring(argument or ""):gsub("^%s+", ""):gsub("%s+$", "")
    if wanted == "" then
        return false, "expected a screenshot name or last"
    end
    local dir = self:screenshotDir()

    local name
    if wanted:lower() == "last" then
        local shots, listErr = self:screenshots()
        if not shots then
            return false, listErr or "cannot list screenshots"
        end
        if #shots == 0 then
            return false, "no screenshots in " .. dir
        end
        -- screenshots() sorts newest first, so the first entry is `last`.
        name = shots[1].name
    else
        name = safeShotName(wanted)
        if not name then
            return false, "bad screenshot name"
        end
    end

    local path = dir .. "/" .. name
    local handle = io.open(path, "rb")
    if not handle then
        return false, "not found: " .. name
    end
    local body = handle:read("*a")
    handle:close()
    if not body or body == "" then
        return false, "empty screenshot: " .. name
    end

    local token = G_reader_settings:readSetting("pageturn_share_token")
    if type(token) ~= "string" or token == "" then
        return false, "share token not configured"
    end

    -- Explicit key first, then cwasync's server, which is already configured
    -- for OPDS/KOSync and points at the same public host.
    local base = G_reader_settings:readSetting("pageturn_share_url")
    if type(base) ~= "string" or base == "" then
        local sync = G_reader_settings:readSetting("cwasync") or {}
        base = sync.server
    end
    if type(base) ~= "string" or base == "" then
        return false, "share url not configured"
    end
    local url = shareUrl(base)
    local client, clientErr = httpClientFor(url)
    if not client then
        return false, clientErr
    end

    -- Uploads a few hundred KB in one string. This blocks the poll loop exactly
    -- like `fetch` does; a Kindle screenshot is not large enough to justify a
    -- coroutine whose failure modes would be harder to see from a reply.
    logger.info("PageTurn: share", name, "to", url)
    local ok, result, code = pcall(client.request, {
        url = url,
        method = "POST",
        source = ltn12.source.string(body),
        headers = {
            ["Content-Type"] = "image/png",
            ["Content-Length"] = tostring(#body),
            ["X-Filename"] = name,
            ["X-PageTurn-Token"] = token,
        },
        redirect = false,
        timeout = 60,
    })
    if not ok then
        return false, "request failed: " .. clip(result, 90)
    end
    local status = tonumber(code)
    if status ~= 200 and status ~= 201 then
        if status == 401 then
            return false, "share token rejected (401)"
        end
        return false, "HTTP " .. clip(code or "?", 30)
    end
    return true, name
end

function PageTurn:handleCommand(raw, host, port)
    local text = tostring(raw):gsub("^%s+", ""):gsub("%s+$", "")
    local cmd, rest = text:match("^(%S+)%s*(.*)$")
    cmd = (cmd or ""):lower()

    -- Pairing has to run before authentication: it is the message that has no
    -- key to sign with yet. It only succeeds on an unpaired plugin.
    if cmd == "pair" then
        self:pair(rest, host, port)
        return
    end

    local payload, authErr, signed = self:authenticate(text, host)
    if not payload then
        logger.warn("PageTurn: rejected", cmd, "from", host, "-", authErr)
        self:reply(authErr, host, port)
        return
    end

    -- From here on only the authenticated payload is parsed. An envelope's
    -- outer "pt1" is never mistaken for a command.
    cmd, rest = payload:match("^(%S+)%s*(.*)$")
    cmd = (cmd or ""):lower()
    logger.dbg("PageTurn: command", cmd, "from", host, port, signed and "signed" or "plain")

    if cmd == "ping" then
        self:reply("pong", host, port)
    elseif cmd == "next" then
        self:turn(1, host, port)
    elseif cmd == "prev" then
        self:turn(-1, host, port)
    elseif cmd == "ok" then
        self:reply("ok", host, port)
    elseif cmd == "diag" then
        self:reply(self:diagJson(), host, port)
    elseif cmd == "status" then
        self:reply(self:statusJson(), host, port)
    elseif cmd == "text" then
        local json, err = self:pageTextJson()
        if json then
            self:reply(json, host, port)
        else
            self:reply("error: " .. tostring(err), host, port)
        end
    elseif cmd == "listen" then
        local ok, detail = self:registerListener(rest, host)
        self:reply(ok and ("ok: " .. detail) or ("error: " .. detail), host, port)
    elseif cmd == "list" then
        self:reply(self:listJson(), host, port)
    elseif cmd == "ls" then
        local books, err = self:listDocuments(rest, MAX_DOCUMENTS)
        if err or not books then
            self:reply("error: " .. tostring(err or "unknown"), host, port)
        else
            local parts = {}
            for _, book in ipairs(books) do
                parts[#parts + 1] = string.format(
                    '{"name":%s,"file":%s}', jsonStr(book.name), jsonStr(book.file))
            end
            self:reply("[" .. table.concat(parts, ",") .. "]", host, port)
        end
    elseif cmd == "progress" then
        local json, err = self:progressJson(MAX_DOCUMENTS)
        if not json then
            self:reply("error: " .. tostring(err), host, port)
        else
            self:reply(json, host, port)
        end
    elseif cmd == "rm" then
        local ok, detail = self:removeBook(rest)
        self:reply(ok and ("ok: " .. detail) or ("error: " .. detail), host, port)
    elseif cmd == "fetch" then
        local ok, success, detail = pcall(function() return self:fetchBook(rest) end)
        if not ok then
            self:reply("error: fetch raised: " .. clip(success, 120), host, port)
        else
            self:reply(success and ("ok: " .. detail) or ("error: " .. detail), host, port)
        end
    elseif cmd == "open" then
        local ok, detail = self:openBook(rest)
        if ok then
            self:reply("ok:" .. detail, host, port)
        else
            self:reply("error: " .. detail, host, port)
        end
    elseif cmd == "shots" then
        local json, err = self:shotsJson()
        if json then
            self:reply(json, host, port)
        else
            self:reply("error: " .. tostring(err), host, port)
        end
    elseif cmd == "share" then
        local ok, success, detail = pcall(function() return self:shareShot(rest) end)
        if not ok then
            self:reply("error: share raised: " .. clip(success, 120), host, port)
        else
            self:reply(success and ("ok: " .. detail) or ("error: " .. detail), host, port)
        end
    elseif cmd == "help" then
        self:reply("ping next prev ok status text listen <port> list ls [path] progress open <path> fetch <url>|<file> rm <path> shots share <name|last> diag help", host, port)
    else
        self:reply("error: unknown command", host, port)
    end
end

-- ---------------------------------------------------------------- menu

-- One-line text setting dialog, shared by the screenshot host and token. An
-- empty value removes the key instead of storing "", so "not configured" has a
-- single representation.
function PageTurn:editSetting(title, key, hint)
    local InputDialog = require("ui/widget/inputdialog")
    local dialog
    dialog = InputDialog:new{
        title = title,
        description = hint,
        input = tostring(G_reader_settings:readSetting(key) or ""),
        buttons = {
            {
                {
                    text = _("Cancel"),
                    callback = function() UIManager:close(dialog) end,
                },
                {
                    text = _("OK"),
                    callback = function()
                        local value = tostring(dialog:getInputText() or "")
                        value = value:gsub("^%s+", ""):gsub("%s+$", "")
                        if value == "" then
                            G_reader_settings:delSetting(key)
                        else
                            G_reader_settings:saveSetting(key, value)
                        end
                        UIManager:close(dialog)
                    end,
                },
            },
        },
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

function PageTurn:addToMainMenu(menu_items)
    menu_items.pageturn = {
        text = _("PageTurn (remote)"),
        sorting_hint = "tools",
        sub_item_table = {
            {
                text_func = function()
                    return shared.running and _("Stop listening") or _("Start listening")
                end,
                callback = function()
                    if shared.running then
                        self:stop()
                    else
                        self:start()
                    end
                end,
            },
            {
                text_func = function()
                    return string.format(_("Port (%d)"), self.port)
                end,
                keep_menu_open = true,
                callback = function(touchmenu_instance)
                    local InputDialog = require("ui/widget/inputdialog")
                    local dialog
                    dialog = InputDialog:new{
                        title = _("UDP port"),
                        input = tostring(self.port),
                        input_type = "number",
                        buttons = {
                            {
                                {
                                    text = _("Cancel"),
                                    callback = function() UIManager:close(dialog) end,
                                },
                                {
                                    text = _("OK"),
                                    callback = function()
                                        local value = tonumber(dialog:getInputText())
                                        if value and value > 0 and value < 65536 then
                                            self.port = value
                                            G_reader_settings:saveSetting("pageturn_port", value)
                                            self:stop()
                                            self:start()
                                        end
                                        UIManager:close(dialog)
                                    end,
                                },
                            },
                        },
                    }
                    UIManager:show(dialog)
                    dialog:onShowKeyboard()
                    if touchmenu_instance then
                        touchmenu_instance:updateItems()
                    end
                end,
            },
            {
                text = _("Start automatically"),
                checked_func = function()
                    return G_reader_settings:isTrue("pageturn_autostart")
                end,
                callback = function()
                    G_reader_settings:flipNilOrFalse("pageturn_autostart")
                    if G_reader_settings:isTrue("pageturn_autostart") then
                        self:start()
                    end
                end,
            },
            {
                text_func = function()
                    local hex = authKeyHex()
                    if hex then
                        return string.format(_("Paired phone (%s) - tap to forget"), hex:sub(1, 8))
                    end
                    return _("Not paired - pair from the app")
                end,
                callback = function()
                    if not authKeyHex() then
                        UIManager:show(InfoMessage:new{
                            text = _("Open the app's settings and tap Pair this phone."),
                        })
                        return
                    end
                    G_reader_settings:delSetting("pageturn_udp_key")
                    G_reader_settings:delSetting("pageturn_udp_counter")
                    resetAuthState()
                    UIManager:show(InfoMessage:new{
                        text = _("Pairing forgotten. The phone must pair again."),
                    })
                end,
            },
            {
                text = _("Require signed commands"),
                checked_func = function()
                    return strictEnabled()
                end,
                callback = function()
                    -- Off by default: a plugin with a key and strict off still
                    -- accepts an old phone, logging every unsigned packet, so a
                    -- half-upgraded pair keeps reading.
                    G_reader_settings:flipNilOrFalse("pageturn_udp_strict")
                end,
            },
            {
                text = _("Screenshot upload"),
                sub_item_table = {
                    {
                        text_func = function()
                            local url = G_reader_settings:readSetting("pageturn_share_url")
                            return string.format(_("Host (%s)"), url or _("cwasync server"))
                        end,
                        keep_menu_open = true,
                        callback = function()
                            self:editSetting(_("Screenshot host"),
                                "pageturn_share_url",
                                _("e.g. https://books.example.dev; empty uses the cwasync server"))
                        end,
                    },
                    {
                        text_func = function()
                            local token = G_reader_settings:readSetting("pageturn_share_token")
                            return string.format(_("Share token (%s)"), token and _("set") or _("not set"))
                        end,
                        keep_menu_open = true,
                        callback = function()
                            self:editSetting(_("Share token"),
                                "pageturn_share_token",
                                _("Shared token for POST /shots; reads are public"))
                        end,
                    },
                },
            },
        },
    }
end

-- Deliberately no onCloseWidget handler. This plugin is global: closing the
-- file manager to open a book is normal and must not drop the listener. The
-- socket dies with the process, and the menu Stop entry is the explicit exit.

return PageTurn
