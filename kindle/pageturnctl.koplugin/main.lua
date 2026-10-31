local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local logger = require("logger")
local socket = require("socket")
local _ = require("gettext")

--[[
    Library-level remote control over UDP.

    Unlike pageturn.koplugin this one is global: it stays alive in the file
    browser, so a phone can list what the device holds and open a book without
    anyone touching the Kindle.

    Commands (plain text datagrams, default port 9098):

      ping                -> "pong"
      diag                -> JSON describing which UI APIs exist
      status              -> JSON: reading state, battery, frontlight
      list                -> JSON array of recent books
      open <path>         -> "ok" or "error: <reason>"
      help                -> command summary

    Replies are JSON so the phone can show real state instead of guessing.
    Every handler is wrapped: a bad API must never take KOReader down.
]]

local DEFAULT_PORT = 9098
local POLL_INTERVAL = 0.1
local MAX_HISTORY = 20
local MAX_DOCUMENTS = 250
local DOCUMENTS_ROOT = "/mnt/us/documents"

-- KOReader opens all of these; anything else in the tree is cover art, sidecars
-- or the plugin itself.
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
}

-- Scheduled on UIManager, so it must never raise: an error inside a UIManager
-- task takes the whole application down. Assigned below, after the class.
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
    logger.warn("PageTurnCtl: probe failed:", result)
    return default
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

local PageTurnCtl = WidgetContainer:extend{
    name = "pageturnctl",
    is_doc_only = false,
}

function PageTurnCtl:init()
    self.port = G_reader_settings:readSetting("pageturnctl_port") or DEFAULT_PORT
    -- The menu may not exist yet depending on which UI is constructing us.
    if self.ui and self.ui.menu then
        self.ui.menu:registerToMainMenu(self)
    end
    if G_reader_settings:isTrue("pageturnctl_autostart") then
        self:start()
    end
end

function PageTurnCtl:start()
    if shared.running then
        return
    end
    local udp = socket.udp4()
    if not udp then
        UIManager:show(InfoMessage:new{ text = _("PageTurnCtl: could not create UDP socket") })
        return
    end
    local ok, err = udp:setsockname("*", self.port)
    if not ok then
        udp:close()
        -- The reader instance may race the file manager for the port; that is
        -- expected and harmless because the winner keeps serving.
        logger.info("PageTurnCtl: bind skipped", err)
        return
    end
    udp:settimeout(0)
    shared.udp = udp
    shared.running = true
    shared.owner = self
    UIManager:scheduleIn(POLL_INTERVAL, pollTick)
    logger.info("PageTurnCtl: listening on UDP", self.port)
end

function PageTurnCtl:stop()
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
    logger.info("PageTurnCtl: stopped")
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
                logger.warn("PageTurnCtl: command failed", herr)
            end
        end
    end)
    if not ok then
        logger.warn("PageTurnCtl: poll failed", err)
    end
    -- Single scheduling point, re-checked after every tick: the owner can go
    -- away between ticks and that must stop the loop, not crash it.
    if shared.running and shared.udp and shared.owner then
        UIManager:scheduleIn(POLL_INTERVAL, pollTick)
    end
end

function PageTurnCtl:reply(message, host, port)
    if host and port and shared.udp then
        shared.udp:sendto(message, host, port)
    end
end

-- ---------------------------------------------------------------- commands

function PageTurnCtl:readingState()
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

function PageTurnCtl:statusJson()
    local state = self:readingState()
    local battery = -1
    local light = -1
    local device = getDevice()
    if device then
        battery = try(function() return device:getPowerDevice():getCapacity() end, -1) or -1
        light = try(function()
            if device:hasFrontlight() then
                return device:getPowerDevice():getIntensity()
            end
            return -1
        end, -1) or -1
    end
    return string.format(
        '{"in_book":%s,"book":%s,"page":%d,"pages":%d,"percent":%d,"battery":%d,"light":%d}',
        tostring(state.in_book), jsonStr(state.book), state.page, state.pages,
        state.percent, battery, light)
end

function PageTurnCtl:listJson()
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

function PageTurnCtl:diagJson()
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
    return string.format(
        '{"ui":%s,"ui_name":%s,"ui_openFile":%s,"ui_switchDocument":%s,' ..
        '"reader_instance":%s,"reader_switchDocument":%s,"readhistory":%s,' ..
        '"has_frontlight":%s,"intensity":%s}',
        jsonStr(ui and "yes" or "no"),
        jsonStr(ui and ui.name or ""),
        tostring(ui and ui.openFile ~= nil),
        tostring(ui and ui.switchDocument ~= nil),
        tostring(reader ~= nil),
        tostring(reader ~= nil and reader.switchDocument ~= nil),
        tostring(has_history),
        tostring(has_frontlight),
        intensity == "nil" and "null" or jsonStr(intensity))
end

-- Walks the documents tree rather than reading history: history only knows what
-- was opened, which is exactly the wrong set for "what is installed".
function PageTurnCtl:listDocuments(root, limit)
    local out = {}
    if type(root) ~= "string" or root == "" then
        root = DOCUMENTS_ROOT
    end
    -- Only ever look under the user-visible tree.
    if root:sub(1, 7) ~= "/mnt/us" then
        return out, "path outside /mnt/us"
    end
    local handle = io.popen(string.format('find "%s" -type f 2>/dev/null', root))
    if not handle then
        return out, "find failed"
    end
    for line in handle:lines() do
        local ext = line:match("%.([%w]+)$")
        if ext and EBOOK_EXTENSIONS[ext:lower()] then
            out[#out + 1] = string.format(
                '{"name":%s,"file":%s}',
                jsonStr(line:match("([^/]+)$") or line), jsonStr(line))
            if #out >= limit then
                break
            end
        end
    end
    handle:close()
    return out
end

-- Tries the reader first, then the file manager. Returns ok plus the name of
-- the API that worked, so failures can be diagnosed from the reply alone.
function PageTurnCtl:openBook(path)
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

function PageTurnCtl:handleCommand(raw, host, port)
    local text = tostring(raw):gsub("^%s+", ""):gsub("%s+$", "")
    local cmd, rest = text:match("^(%S+)%s*(.*)$")
    cmd = (cmd or ""):lower()
    logger.dbg("PageTurnCtl: command", cmd, "from", host, port)

    if cmd == "ping" then
        self:reply("pong", host, port)
    elseif cmd == "diag" then
        self:reply(self:diagJson(), host, port)
    elseif cmd == "status" then
        self:reply(self:statusJson(), host, port)
    elseif cmd == "list" then
        self:reply(self:listJson(), host, port)
    elseif cmd == "ls" then
        local books, err = self:listDocuments(rest, MAX_DOCUMENTS)
        if err then
            self:reply("error: " .. err, host, port)
        else
            self:reply("[" .. table.concat(books, ",") .. "]", host, port)
        end
    elseif cmd == "open" then
        local ok, detail = self:openBook(rest)
        if ok then
            self:reply("ok:" .. detail, host, port)
        else
            self:reply("error: " .. detail, host, port)
        end
    elseif cmd == "help" then
        self:reply("ping diag status list ls [path] open <path> help", host, port)
    else
        self:reply("error: unknown command", host, port)
    end
end

-- ---------------------------------------------------------------- menu

function PageTurnCtl:addToMainMenu(menu_items)
    menu_items.pageturnctl = {
        text = _("PageTurn control (remote)"),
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
                                            G_reader_settings:saveSetting("pageturnctl_port", value)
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
                    return G_reader_settings:isTrue("pageturnctl_autostart")
                end,
                callback = function()
                    G_reader_settings:flipNilOrFalse("pageturnctl_autostart")
                    if G_reader_settings:isTrue("pageturnctl_autostart") then
                        self:start()
                    end
                end,
            },
        },
    }
end

-- Deliberately no onCloseWidget handler. This plugin is global: closing the
-- file manager to open a book is normal and must not drop the listener. The
-- socket dies with the process, and the menu Stop entry is the explicit exit.

return PageTurnCtl
