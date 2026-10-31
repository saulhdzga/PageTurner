local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local logger = require("logger")
local socket = require("socket")
local _ = require("gettext")

--[[
    Remote page turning over UDP.

    Commands (plain text datagrams):
      ping   -> replies "pong" (used to verify the right device is listening)
      next   -> next page
      prev   -> previous page
      ok     -> replies "ok" without turning

    Default port 9099.
]]

local DEFAULT_PORT = 9099
local POLL_INTERVAL = 0.1

local PageTurn = WidgetContainer:extend{
    name = "pageturn",
    is_doc_only = true,
}

function PageTurn:init()
    self.port = G_reader_settings:readSetting("pageturn_port") or DEFAULT_PORT
    self.running = false
    self.udp = nil
    self.poll = function() self:onPoll() end
    self.ui.menu:registerToMainMenu(self)
    if G_reader_settings:isTrue("pageturn_autostart") then
        self:start()
    end
end

function PageTurn:start()
    if self.running then return end
    local udp = socket.udp4()
    if not udp then
        UIManager:show(InfoMessage:new{ text = _("PageTurn: could not create UDP socket") })
        return
    end
    local ok, err = udp:setsockname("*", self.port)
    if not ok then
        udp:close()
        UIManager:show(InfoMessage:new{
            text = string.format(_("PageTurn: cannot bind UDP %d (%s)"), self.port, tostring(err)),
        })
        logger.warn("PageTurn: bind failed", err)
        return
    end
    udp:settimeout(0)
    self.udp = udp
    self.running = true
    UIManager:scheduleIn(POLL_INTERVAL, self.poll)
    UIManager:show(InfoMessage:new{
        text = string.format(_("PageTurn listening on UDP %d"), self.port),
        timeout = 2,
    })
    logger.info("PageTurn: listening on UDP", self.port)
end

function PageTurn:stop()
    if not self.running then return end
    self.running = false
    UIManager:unschedule(self.poll)
    if self.udp then
        self.udp:close()
        self.udp = nil
    end
    logger.info("PageTurn: stopped")
end

function PageTurn:onPoll()
    if not self.running or not self.udp then return end
    -- Drain everything queued, then reschedule.
    while true do
        local data, host, port = self.udp:receivefrom()
        if not data then break end
        self:handleCommand(data, host, port)
    end
    UIManager:scheduleIn(POLL_INTERVAL, self.poll)
end

function PageTurn:reply(msg, host, port)
    if host and port and self.udp then
        self.udp:sendto(msg, host, port)
    end
end

function PageTurn:handleCommand(raw, host, port)
    local cmd = tostring(raw):gsub("^%s+", ""):gsub("%s+$", ""):lower()
    logger.dbg("PageTurn: command", cmd, "from", host, port)

    if cmd == "ping" then
        self:reply("pong", host, port)
    elseif cmd == "ok" then
        self:reply("ok", host, port)
    elseif cmd == "next" then
        self.ui:handleEvent(Event:new("GotoViewRel", 1))
        self:reply("ok", host, port)
    elseif cmd == "prev" then
        self.ui:handleEvent(Event:new("GotoViewRel", -1))
        self:reply("ok", host, port)
    else
        self:reply("unknown", host, port)
    end
end

-- Doc-only plugins are re-instantiated per document; release the port on exit
-- or the next bind fails with "address already in use".
function PageTurn:onCloseDocument()
    self:stop()
end

function PageTurn:onCloseWidget()
    self:stop()
end

function PageTurn:addToMainMenu(menu_items)
    menu_items.pageturn = {
        text = _("PageTurn (remote)"),
        sorting_hint = "tools",
        sub_item_table = {
            {
                text_func = function()
                    return self.running and _("Stop listening") or _("Start listening")
                end,
                callback = function()
                    if self.running then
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
                        title = _("PageTurn UDP port"),
                        input = tostring(self.port),
                        input_type = "number",
                        buttons = {{
                            {
                                text = _("Cancel"),
                                id = "close",
                                callback = function() UIManager:close(dialog) end,
                            },
                            {
                                text = _("Save"),
                                callback = function()
                                    local n = tonumber(dialog:getInputText())
                                    if n and n > 0 and n < 65536 then
                                        local was_running = self.running
                                        if was_running then self:stop() end
                                        self.port = n
                                        G_reader_settings:saveSetting("pageturn_port", n)
                                        if was_running then self:start() end
                                    end
                                    UIManager:close(dialog)
                                    if touchmenu_instance then touchmenu_instance:updateItems() end
                                end,
                            },
                        }},
                    }
                    UIManager:show(dialog)
                    dialog:onShowKeyboard()
                end,
            },
            {
                text = _("Start automatically with a document"),
                checked_func = function()
                    return G_reader_settings:isTrue("pageturn_autostart")
                end,
                callback = function()
                    G_reader_settings:flipNilOrFalse("pageturn_autostart")
                end,
            },
        },
    }
end

return PageTurn
