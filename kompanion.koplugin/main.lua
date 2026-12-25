-- Kompanion KOReader Plugin
-- Pulls book IDs queued from the Kompanion Android app via your self-hosted relay
-- and downloads the e-book files directly onto your Kindle.

local DataStorage = require("datastorage")
local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local InputDialog = require("ui/widget/inputdialog")
local LuaSettings = require("luasettings")
local Menu = require("ui/widget/menu")
local NetworkMgr = require("ui/network/manager")
local ReaderUI = require("apps/reader/readerui")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local _ = require("gettext")

-- Resolve sibling modules cleanly inside KOReader
local PLUGIN_DIR = (debug.getinfo(1, "S").source or ""):match("^@(.*)/[^/]+$") or "."
if not package.path:find(PLUGIN_DIR .. "/?.lua", 1, true) then
    package.path = PLUGIN_DIR .. "/?.lua;" .. package.path
end

local api = require("kompanion_api")
local http_mod = require("kompanion_http")
local resolver = require("kompanion_resolver")

local function defaultDownloadDir()
    local okLfs, lfs = pcall(require, "lfs")
    if okLfs and lfs and lfs.attributes("/mnt/us", "mode") == "directory" then
        return "/mnt/us/documents/Kompanion"
    end
    return DataStorage:getFullDataDir() .. "/../books/Kompanion"
end

local Kompanion = WidgetContainer:extend{
    name = "kompanion",
    is_doc_only = false,
}

function Kompanion:init()
    self.settings_path = DataStorage:getSettingsDir() .. "/kompanion.lua"
    self.settings = LuaSettings:open(self.settings_path)
    self.last_auto_sync = 0
    self.http_client = http_mod.newClient()
    self.ui.menu:registerToMainMenu(self)
end

local DEFAULT_RELAY_URL = "https://kompanion-relay-aqc3hxahnq-as.a.run.app"

function Kompanion:getConfig()
    local savedUrl = self.settings:readSetting("relay_url")
    if not savedUrl or savedUrl == "" then
        savedUrl = DEFAULT_RELAY_URL
    end
    return {
        relay_url = savedUrl,
        api_token = self.settings:readSetting("api_token") or "",
        device_id = self.settings:readSetting("device_id") or "default",
        download_dir = self.settings:readSetting("download_dir") or defaultDownloadDir(),
        auto_sync_wifi = self.settings:readSetting("auto_sync_wifi") == true,
    }
end

function Kompanion:saveSetting(key, value)
    self.settings:saveSetting(key, value)
    self.settings:flush()
end

function Kompanion:promptText(title, currentValue, onSave)
    local dlg
    dlg = InputDialog:new{
        title = title,
        input = tostring(currentValue or ""),
        buttons = {
            {
                {
                    text = _("Cancel"),
                    callback = function()
                        UIManager:close(dlg)
                    end,
                },
                {
                    text = _("Save"),
                    is_enter_default = true,
                    callback = function()
                        local val = dlg:getInputText()
                        UIManager:close(dlg)
                        onSave(val)
                    end,
                },
            },
        },
    }
    UIManager:show(dlg)
    dlg:onShowKeyboard()
end

function Kompanion:showMessage(text, timeout)
    UIManager:show(InfoMessage:new{
        text = text,
        timeout = timeout,
    })
end

function Kompanion:testConnection()
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL first."))
        return
    end
    NetworkMgr:runWhenOnline(function()
        local ok, info, err = api.health(cfg, self.http_client)
        if not ok then
            self:showMessage(_("Relay connection failed:\n") .. tostring(err))
            return
        end
        local items, qErr = api.listQueue(cfg, "pending", self.http_client)
        if not items then
            self:showMessage(_("Relay reachable, but auth/queue check failed:\n") .. tostring(qErr))
            return
        end
        self:showMessage(string.format(
            _("Connected to %s v%s\nPending books: %d"),
            tostring(info.service or "kompanion-relay"),
            tostring(info.version or "?"),
            #items
        ), 4)
    end)
end

function Kompanion:syncQueue(silent)
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        if not silent then
            self:showMessage(_("Please set your Kompanion Relay URL in Settings."))
        end
        return
    end
    NetworkMgr:runWhenOnline(function()
        local notice
        if not silent then
            notice = InfoMessage:new{ text = _("Syncing Kompanion queue...") }
            UIManager:show(notice)
            UIManager:forceRePaint()
        end

        local summary, err = resolver.syncPendingQueue(cfg, cfg.download_dir, api, self.http_client)

        if notice then
            UIManager:close(notice)
        end

        if not summary then
            if not silent then
                self:showMessage(_("Kompanion sync failed:\n") .. tostring(err))
            end
            return
        end

        if summary.downloaded > 0 then
            UIManager:broadcastEvent(Event:new("RefreshFileManager"))
        end

        if not silent or summary.downloaded > 0 then
            if summary.total == 0 then
                self:showMessage(_("Kompanion: no pending books queued."), 3)
            else
                self:showMessage(string.format(
                    _("Kompanion sync complete\nDownloaded: %d\nFailed: %d"),
                    summary.downloaded,
                    summary.failed
                ), 5)
            end
        end
    end)
end

function Kompanion:downloadSingleItem(item)
    local cfg = self:getConfig()
    NetworkMgr:runWhenOnline(function()
        local catalogs = api.listCatalogs(cfg, self.http_client) or {}
        pcall(api.updateItem, cfg, item.queue_id, { status = "downloading" }, self.http_client)
        local ok, pathOrErr = resolver.downloadItem(item, cfg.download_dir, catalogs, self.http_client)
        if ok then
            pcall(api.updateItem, cfg, item.queue_id, {
                status = "downloaded",
                saved_path = pathOrErr,
                error_message = "",
            }, self.http_client)
            UIManager:broadcastEvent(Event:new("RefreshFileManager"))
            self:showMessage(_("Downloaded:\n") .. tostring(item.title), 3)
        else
            pcall(api.updateItem, cfg, item.queue_id, {
                status = "failed",
                error_message = tostring(pathOrErr),
            }, self.http_client)
            self:showMessage(_("Download failed:\n") .. tostring(pathOrErr), 5)
        end
    end)
end

function Kompanion:openQueueMenu()
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL in Settings."))
        return
    end
    NetworkMgr:runWhenOnline(function()
        local items, err = api.listQueue(cfg, nil, self.http_client)
        if not items then
            self:showMessage(_("Failed to load queue:\n") .. tostring(err))
            return
        end
        if #items == 0 then
            self:showMessage(_("Your Kompanion queue is empty."), 3)
            return
        end

        local entries = {}
        local menuWidget
        for _, item in ipairs(items) do
            local badge = "[" .. string.upper(tostring(item.status or "?")) .. "] "
            local label = badge .. tostring(item.title or "Untitled")
            if item.author and item.author ~= "" then
                label = label .. " — " .. tostring(item.author)
            end
            entries[#entries + 1] = {
                text = label,
                mandatory = tostring(item.source or "") .. ":" .. tostring(item.book_id or ""),
                callback = function()
                    if item.status == "downloaded" and item.saved_path and item.saved_path ~= "" then
                        UIManager:close(menuWidget)
                        ReaderUI:showReader(item.saved_path)
                    else
                        UIManager:close(menuWidget)
                        self:downloadSingleItem(item)
                    end
                end,
            }
        end

        menuWidget = Menu:new{
            title = _("Kompanion Queue"),
            item_table = entries,
            is_borderless = true,
            is_popout = false,
        }
        UIManager:show(menuWidget)
    end)
end

function Kompanion:onNetworkConnected()
    local cfg = self:getConfig()
    if not cfg.auto_sync_wifi or cfg.relay_url == "" then
        return
    end
    local now = os.time()
    if now - self.last_auto_sync < 60 then
        return
    end
    self.last_auto_sync = now
    self:syncQueue(true)
end

function Kompanion:addToMainMenu(menu_items)
    menu_items.kompanion = {
        text = _("Kompanion"),
        sorting_hint = "tools",
        sub_item_table = {
            {
                text = _("Sync & download queued books"),
                callback = function()
                    self:syncQueue(false)
                end,
            },
            {
                text = _("Link Kindle (6-digit code)"),
                callback = function()
                    self:linkWithCode()
                end,
            },
            {
                text = _("View queue"),
                callback = function()
                    self:openQueueMenu()
                end,
            },
            {
                text = _("Test relay connection"),
                callback = function()
                    self:testConnection()
                end,
            },
            {
                text = _("Settings"),
                sub_item_table = {
                    {
                        text_func = function()
                            local u = self:getConfig().relay_url
                            return _("Relay URL: ") .. (u ~= "" and u or _("(not set)"))
                        end,
                        callback = function()
                            self:promptText(_("Kompanion Relay URL"), self:getConfig().relay_url, function(val)
                                self:saveSetting("relay_url", val:gsub("%s+$", ""))
                            end)
                        end,
                    },
                    {
                        text = _("API Token"),
                        callback = function()
                            self:promptText(_("Kompanion API Token"), self:getConfig().api_token, function(val)
                                self:saveSetting("api_token", val)
                            end)
                        end,
                    },
                    {
                        text_func = function()
                            return _("Device ID: ") .. self:getConfig().device_id
                        end,
                        callback = function()
                            self:promptText(_("Device ID"), self:getConfig().device_id, function(val)
                                local cleaned = val:gsub("^%s+", ""):gsub("%s+$", "")
                                if cleaned == "" then cleaned = "default" end
                                self:saveSetting("device_id", cleaned)
                            end)
                        end,
                    },
                    {
                        text_func = function()
                            return _("Download folder: ") .. self:getConfig().download_dir
                        end,
                        callback = function()
                            self:promptText(_("Download Folder"), self:getConfig().download_dir, function(val)
                                if val ~= "" then
                                    self:saveSetting("download_dir", val)
                                end
                            end)
                        end,
                    },
                    {
                        text = _("Auto-sync on Wi-Fi"),
                        checked_func = function()
                            return self:getConfig().auto_sync_wifi
                        end,
                        callback = function()
                            self:saveSetting("auto_sync_wifi", not self:getConfig().auto_sync_wifi)
                        end,
                    },
                },
            },
        },
    }
end

return Kompanion
