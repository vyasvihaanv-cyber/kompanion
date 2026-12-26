-- Kompanion KOReader Plugin
-- Pulls book IDs queued from the Kompanion Android app or Kompanion Cloud
-- and downloads e-book files directly onto your Kindle with minimal RAM usage.

local WidgetContainer = require("ui/widget/container/widgetcontainer")
local _ = require("gettext")

-- Resolve sibling modules cleanly inside KOReader
local PLUGIN_DIR = (debug.getinfo(1, "S").source or ""):match("^@(.*)/[^/]+$") or "."
if not package.path:find(PLUGIN_DIR .. "/?.lua", 1, true) then
    package.path = PLUGIN_DIR .. "/?.lua;" .. package.path
end

local DEFAULT_RELAY_URL = "https://kompanion-relay-aqc3hxahnq-as.a.run.app"
local MAX_QUEUE_MENU_ITEMS = 50

local function defaultDownloadDir()
    local DataStorage = require("datastorage")
    local okLfs, lfs = pcall(require, "lfs")
    if okLfs and lfs and lfs.attributes("/mnt/us", "mode") == "directory" then
        return "/mnt/us/documents/Kompanion"
    end
    return DataStorage:getFullDataDir() .. "/../books/Kompanion"
end

local function trim(val)
    return (tostring(val or ""):gsub("^%s+", ""):gsub("%s+$", ""))
end

local Kompanion = WidgetContainer:extend{
    name = "kompanion",
    is_doc_only = false,
}

function Kompanion:init()
    self.last_auto_sync = 0
    self.ui.menu:registerToMainMenu(self)
end

function Kompanion:getSettings()
    if not self.settings then
        local DataStorage = require("datastorage")
        local LuaSettings = require("luasettings")
        self.settings_path = DataStorage:getSettingsDir() .. "/kompanion.lua"
        self.settings = LuaSettings:open(self.settings_path)
    end
    return self.settings
end

function Kompanion:getConfig()
    local settings = self:getSettings()
    local savedUrl = settings:readSetting("relay_url")
    if not savedUrl or savedUrl == "" then
        savedUrl = DEFAULT_RELAY_URL
    end
    return {
        relay_url = savedUrl,
        api_token = settings:readSetting("api_token") or "",
        device_id = settings:readSetting("device_id") or "default",
        download_dir = settings:readSetting("download_dir") or defaultDownloadDir(),
        auto_sync_wifi = settings:readSetting("auto_sync_wifi") == true,
        auto_update_check = settings:readSetting("auto_update_check") ~= false,
    }
end

function Kompanion:saveSetting(key, value)
    local settings = self:getSettings()
    settings:saveSetting(key, value)
    settings:flush()
end

function Kompanion:showMessage(text, timeout)
    local InfoMessage = require("ui/widget/infomessage")
    local UIManager = require("ui/uimanager")
    UIManager:show(InfoMessage:new{
        text = text,
        timeout = timeout,
    })
end

function Kompanion:safeCall(fn)
    local ok, err = pcall(fn)
    if not ok then
        pcall(function()
            self:showMessage(_("Kompanion error:\n") .. tostring(err), 6)
        end)
    end
end

function Kompanion:promptText(title, currentValue, onSave)
    local InputDialog = require("ui/widget/inputdialog")
    local UIManager = require("ui/uimanager")
    local dlg
    dlg = InputDialog:new{
        title = title,
        input = tostring(currentValue or ""),
        buttons = {
            {
                {
                    text = _("Cancel"),
                    id = "close",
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
                        self:safeCall(function()
                            onSave(val)
                        end)
                    end,
                },
            },
        },
    }
    UIManager:show(dlg)
    if dlg.onShowKeyboard then
        dlg:onShowKeyboard()
    end
end

function Kompanion:linkWithCode()
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL first."))
        return
    end
    local InputDialog = require("ui/widget/inputdialog")
    local UIManager = require("ui/uimanager")
    local dlg
    dlg = InputDialog:new{
        title = _("Link Kindle (6-Digit Code)"),
        description = _("Enter the 6-digit code from the Kompanion app or web."),
        input = "",
        input_hint = "123456",
        input_type = "number",
        buttons = {
            {
                {
                    text = _("Cancel"),
                    id = "close",
                    callback = function()
                        UIManager:close(dlg)
                    end,
                },
                {
                    text = _("Link"),
                    is_enter_default = true,
                    callback = function()
                        local rawCode = dlg:getInputText()
                        UIManager:close(dlg)
                        self:safeCall(function()
                            self:submitPairCode(rawCode)
                        end)
                    end,
                },
            },
        },
    }
    UIManager:show(dlg)
    if dlg.onShowKeyboard then
        dlg:onShowKeyboard()
    end
end

function Kompanion:submitPairCode(rawCode)
    local cleaned = tostring(rawCode or ""):gsub("[%s%-]+", "")
    if not cleaned:match("^%d%d%d%d%d%d$") then
        self:showMessage(_("Please enter a valid 6-digit code."), 4)
        return
    end

    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL first."))
        return
    end

    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local InfoMessage = require("ui/widget/infomessage")
            local UIManager = require("ui/uimanager")
            local notice = InfoMessage:new{ text = _("Linking Kindle with Kompanion...") }
            UIManager:show(notice)
            if UIManager.forceRePaint then
                UIManager:forceRePaint()
            end

            local api = require("kompanion_api")
            local http_mod = require("kompanion_http")
            local client = http_mod.newClient()
            local res, err = api.claimPairCode(cfg, cleaned, "kindle", client)
            client = nil

            UIManager:close(notice)

            if not res then
                collectgarbage("collect")
                self:showMessage(_("Linking failed:\n") .. tostring(err), 5)
                return
            end

            self:saveSetting("api_token", tostring(res.sync_key))
            if res.device_id and tostring(res.device_id) ~= "" then
                self:saveSetting("device_id", tostring(res.device_id))
            end
            res = nil
            collectgarbage("collect")
            self:showMessage(_("Kindle linked!\nYou can now sync books from Kompanion."), 4)
        end)
    end)
end

function Kompanion:testConnection()
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL first."))
        return
    end
    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local api = require("kompanion_api")
            local http_mod = require("kompanion_http")
            local client = http_mod.newClient()
            local ok, info, err = api.health(cfg, client)
            if not ok then
                client = nil
                collectgarbage("collect")
                self:showMessage(_("Relay connection failed:\n") .. tostring(err))
                return
            end
            local items, qErr = api.listQueue(cfg, "pending", client)
            client = nil
            if not items then
                collectgarbage("collect")
                self:showMessage(_("Relay reachable, but auth/queue check failed:\n") .. tostring(qErr))
                return
            end
            local pendingCount = #items
            items = nil
            local service = tostring(info.service or "kompanion-relay")
            local version = tostring(info.version or "?")
            info = nil
            collectgarbage("collect")
            self:showMessage(string.format(
                _("Connected to %s v%s\nPending books: %d"),
                service,
                version,
                pendingCount
            ), 4)
        end)
    end)
end

function Kompanion:getVersion()
    local updater = require("kompanion_updater")
    return updater.currentVersion(PLUGIN_DIR)
end

-- silent = true: background check (no messages unless an update exists).
function Kompanion:checkForUpdates(silent)
    local function run()
        self:safeCall(function()
            local UIManager = require("ui/uimanager")
            local notice
            if not silent then
                local InfoMessage = require("ui/widget/infomessage")
                notice = InfoMessage:new{ text = _("Checking for Kompanion updates...") }
                UIManager:show(notice)
                if UIManager.forceRePaint then
                    UIManager:forceRePaint()
                end
            end

            local updater = require("kompanion_updater")
            local http_mod = require("kompanion_http")
            local client = http_mod.newClient()
            local latest, err = updater.checkLatest(client)
            client = nil
            if notice then
                UIManager:close(notice)
            end
            self:saveSetting("last_update_check", os.time())

            if not latest then
                collectgarbage("collect")
                if not silent then
                    self:showMessage(_("Update check failed:\n") .. tostring(err), 5)
                end
                return
            end

            local current = updater.currentVersion(PLUGIN_DIR)
            if updater.compareVersions(latest.version, current) <= 0 then
                latest = nil
                collectgarbage("collect")
                if not silent then
                    self:showMessage(string.format(_("Kompanion is up to date (v%s)."), current), 3)
                end
                return
            end

            local ConfirmBox = require("ui/widget/confirmbox")
            UIManager:show(ConfirmBox:new{
                text = string.format(
                    _("Kompanion v%s is available (you have v%s).\n\nUpdate now?"),
                    latest.version,
                    current
                ),
                ok_text = _("Update"),
                cancel_text = _("Later"),
                ok_callback = function()
                    self:installUpdate(latest.tag, latest.version)
                end,
            })
        end)
    end

    if silent then
        run()
    else
        local NetworkMgr = require("ui/network/manager")
        NetworkMgr:runWhenOnline(run)
    end
end

function Kompanion:installUpdate(tag, version)
    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local UIManager = require("ui/uimanager")
            local InfoMessage = require("ui/widget/infomessage")
            local notice = InfoMessage:new{ text = string.format(_("Downloading Kompanion v%s..."), version) }
            UIManager:show(notice)
            if UIManager.forceRePaint then
                UIManager:forceRePaint()
            end

            local updater = require("kompanion_updater")
            local http_mod = require("kompanion_http")
            local client = http_mod.newClient()
            local files, err = updater.listReleaseFiles(client, tag)
            local ok = false
            if files then
                ok, err = updater.installFiles(client, PLUGIN_DIR, files)
            end
            files = nil
            client = nil
            UIManager:close(notice)
            collectgarbage("collect")

            if not ok then
                self:showMessage(_("Update failed:\n") .. tostring(err), 6)
                return
            end

            local doneText = string.format(_("Kompanion updated to v%s.\nRestart KOReader to finish."), version)
            if UIManager.askForRestart then
                UIManager:askForRestart(doneText)
            else
                self:showMessage(doneText, 6)
            end
        end)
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
    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local UIManager = require("ui/uimanager")
            local notice
            if not silent then
                local InfoMessage = require("ui/widget/infomessage")
                notice = InfoMessage:new{ text = _("Syncing Kompanion queue...") }
                UIManager:show(notice)
                if UIManager.forceRePaint then
                    UIManager:forceRePaint()
                end
            end

            local api = require("kompanion_api")
            local http_mod = require("kompanion_http")
            local resolver = require("kompanion_resolver")
            local client = http_mod.newClient()
            local summary, err = resolver.syncPendingQueue(cfg, cfg.download_dir, api, client)
            client = nil

            if notice then
                UIManager:close(notice)
            end

            if not summary then
                collectgarbage("collect")
                if not silent then
                    self:showMessage(_("Kompanion sync failed:\n") .. tostring(err))
                end
                return
            end

            local downloaded = summary.downloaded
            local failed = summary.failed
            local total = summary.total
            summary = nil

            if downloaded > 0 then
                local Event = require("ui/event")
                UIManager:broadcastEvent(Event:new("RefreshFileManager"))
            end

            collectgarbage("collect")

            if not silent or downloaded > 0 then
                if total == 0 then
                    self:showMessage(_("Kompanion: no pending books queued."), 3)
                else
                    self:showMessage(string.format(
                        _("Kompanion sync complete\nDownloaded: %d\nFailed: %d"),
                        downloaded,
                        failed
                    ), 5)
                end
            end
        end)
    end)
end

function Kompanion:downloadSingleItem(item)
    local cfg = self:getConfig()
    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local api = require("kompanion_api")
            local http_mod = require("kompanion_http")
            local resolver = require("kompanion_resolver")
            local client = http_mod.newClient()
            local catalogs = {}
            if item.source == "opds" then
                catalogs = api.listCatalogs(cfg, client) or {}
            end
            pcall(api.updateItem, cfg, item.queue_id, { status = "downloading" }, client)
            local ok, pathOrErr = resolver.downloadItem(item, cfg.download_dir, catalogs, client)
            catalogs = nil
            if ok then
                pcall(api.updateItem, cfg, item.queue_id, {
                    status = "downloaded",
                    saved_path = pathOrErr,
                    error_message = "",
                }, client)
                client = nil
                local Event = require("ui/event")
                local UIManager = require("ui/uimanager")
                UIManager:broadcastEvent(Event:new("RefreshFileManager"))
                collectgarbage("collect")
                self:showMessage(_("Downloaded:\n") .. tostring(item.title), 3)
            else
                local errMsg = tostring(pathOrErr):sub(1, 200)
                pcall(api.updateItem, cfg, item.queue_id, {
                    status = "failed",
                    error_message = errMsg,
                }, client)
                client = nil
                collectgarbage("collect")
                self:showMessage(_("Download failed:\n") .. errMsg, 5)
            end
        end)
    end)
end

function Kompanion:openQueueMenu()
    local cfg = self:getConfig()
    if cfg.relay_url == "" then
        self:showMessage(_("Please set your Kompanion Relay URL in Settings."))
        return
    end
    local NetworkMgr = require("ui/network/manager")
    NetworkMgr:runWhenOnline(function()
        self:safeCall(function()
            local api = require("kompanion_api")
            local http_mod = require("kompanion_http")
            local client = http_mod.newClient()
            local items, err = api.listQueue(cfg, nil, client)
            client = nil
            if not items then
                collectgarbage("collect")
                self:showMessage(_("Failed to load queue:\n") .. tostring(err))
                return
            end
            local totalItems = #items
            if totalItems == 0 then
                items = nil
                collectgarbage("collect")
                self:showMessage(_("Your Kompanion queue is empty."), 3)
                return
            end

            local displayCount = math.min(totalItems, MAX_QUEUE_MENU_ITEMS)
            local entries = {}
            local menuWidget
            local UIManager = require("ui/uimanager")

            for i = 1, displayCount do
                local raw = items[i]
                local slim = {
                    queue_id = raw.queue_id,
                    source = raw.source,
                    book_id = raw.book_id,
                    title = raw.title,
                    author = raw.author,
                    format = raw.format,
                    status = raw.status,
                    saved_path = raw.saved_path,
                    catalog_id = raw.catalog_id,
                    acquisition_path = raw.acquisition_path,
                }
                local badge = "[" .. string.upper(tostring(slim.status or "?")) .. "] "
                local label = badge .. tostring(slim.title or "Untitled")
                if slim.author and slim.author ~= "" then
                    label = label .. " — " .. tostring(slim.author)
                end
                local idText = tostring(slim.book_id or "")
                if slim.source == "url" then
                    idText = idText:match("^%a+://([^/?#]+)") or "link"
                end
                entries[#entries + 1] = {
                    text = label,
                    mandatory = tostring(slim.source or "") .. ":" .. idText,
                    callback = function()
                        self:safeCall(function()
                            UIManager:close(menuWidget)
                            if slim.status == "downloaded" and slim.saved_path and slim.saved_path ~= "" then
                                local ReaderUI = require("apps/reader/readerui")
                                ReaderUI:showReader(slim.saved_path)
                            else
                                self:downloadSingleItem(slim)
                            end
                        end)
                    end,
                }
            end
            items = nil
            collectgarbage("collect")

            local menuTitle = _("Kompanion Queue")
            if totalItems > MAX_QUEUE_MENU_ITEMS then
                menuTitle = string.format(_("Kompanion Queue (%d/%d)"), displayCount, totalItems)
            end

            local Menu = require("ui/widget/menu")
            menuWidget = Menu:new{
                title = menuTitle,
                item_table = entries,
                is_borderless = true,
                is_popout = false,
                close_callback = function()
                    for i = 1, #entries do
                        entries[i] = nil
                    end
                    menuWidget = nil
                    collectgarbage("collect")
                end,
            }
            UIManager:show(menuWidget)
        end)
    end)
end

local UPDATE_CHECK_INTERVAL = 24 * 60 * 60

function Kompanion:maybeAutoCheckUpdates(cfg)
    if not cfg.auto_update_check then
        return false
    end
    local last = tonumber(self:getSettings():readSetting("last_update_check")) or 0
    local now = os.time()
    if now - last < UPDATE_CHECK_INTERVAL and now >= last then
        return false
    end
    -- Record the attempt up front so flaky Wi-Fi can't trigger repeated checks.
    self:saveSetting("last_update_check", now)
    local UIManager = require("ui/uimanager")
    local runCheck = function()
        self:checkForUpdates(true)
    end
    if UIManager.scheduleIn then
        UIManager:scheduleIn(15, runCheck)
    else
        runCheck()
    end
    return true
end

function Kompanion:onNetworkConnected()
    local cfg = self:getConfig()
    pcall(self.maybeAutoCheckUpdates, self, cfg)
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
                    self:safeCall(function()
                        self:syncQueue(false)
                    end)
                end,
            },
            {
                text = _("Link Kindle (6-digit code)"),
                callback = function()
                    self:safeCall(function()
                        self:linkWithCode()
                    end)
                end,
            },
            {
                text = _("View queue"),
                callback = function()
                    self:safeCall(function()
                        self:openQueueMenu()
                    end)
                end,
            },
            {
                text = _("Test relay connection"),
                callback = function()
                    self:safeCall(function()
                        self:testConnection()
                    end)
                end,
            },
            {
                text = _("Check for updates"),
                callback = function()
                    self:safeCall(function()
                        self:checkForUpdates(false)
                    end)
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
                            self:safeCall(function()
                                self:promptText(_("Kompanion Relay URL"), self:getConfig().relay_url, function(val)
                                    self:saveSetting("relay_url", trim(val))
                                end)
                            end)
                        end,
                    },
                    {
                        text = _("API Token"),
                        callback = function()
                            self:safeCall(function()
                                self:promptText(_("Kompanion API Token"), self:getConfig().api_token, function(val)
                                    self:saveSetting("api_token", val)
                                end)
                            end)
                        end,
                    },
                    {
                        text_func = function()
                            return _("Device ID: ") .. self:getConfig().device_id
                        end,
                        callback = function()
                            self:safeCall(function()
                                self:promptText(_("Device ID"), self:getConfig().device_id, function(val)
                                    local cleaned = trim(val)
                                    if cleaned == "" then cleaned = "default" end
                                    self:saveSetting("device_id", cleaned)
                                end)
                            end)
                        end,
                    },
                    {
                        text_func = function()
                            return _("Download folder: ") .. self:getConfig().download_dir
                        end,
                        callback = function()
                            self:safeCall(function()
                                self:promptText(_("Download Folder"), self:getConfig().download_dir, function(val)
                                    if val ~= "" then
                                        self:saveSetting("download_dir", val)
                                    end
                                end)
                            end)
                        end,
                    },
                    {
                        text = _("Auto-sync on Wi-Fi"),
                        checked_func = function()
                            return self:getConfig().auto_sync_wifi
                        end,
                        callback = function()
                            self:safeCall(function()
                                self:saveSetting("auto_sync_wifi", not self:getConfig().auto_sync_wifi)
                            end)
                        end,
                    },
                    {
                        text = _("Auto-check for updates (daily on Wi-Fi)"),
                        checked_func = function()
                            return self:getConfig().auto_update_check
                        end,
                        callback = function()
                            self:safeCall(function()
                                self:saveSetting("auto_update_check", not self:getConfig().auto_update_check)
                            end)
                        end,
                    },
                    {
                        text_func = function()
                            local okV, v = pcall(self.getVersion, self)
                            return _("Plugin version: ") .. (okV and tostring(v) or "?")
                        end,
                        keep_menu_open = true,
                        callback = function() end,
                    },
                },
            },
        },
    }
end

return Kompanion
