-- Kompanion relay server REST client (Lua 5.1 / LuaJIT compatible).

local http_mod = require("kompanion_http")

local M = {}

local function trimTrailingSlash(url)
    return (tostring(url or ""):gsub("/+$", ""))
end

local function buildAuthHeaders(cfg, hasJsonBody)
    local headers = {
        ["Accept"] = "application/json",
    }
    if cfg.api_token and cfg.api_token ~= "" then
        headers["Authorization"] = "Bearer " .. tostring(cfg.api_token)
    end
    if hasJsonBody then
        headers["Content-Type"] = "application/json"
    end
    return headers
end

local function getClient(http_client)
    return http_client or http_mod.newClient()
end

function M.health(cfg, http_client)
    local base = trimTrailingSlash(cfg and cfg.relay_url)
    if base == "" then
        return false, nil, "Relay URL is not configured."
    end
    local client = getClient(http_client)
    local res, err = client.request({
        url = base .. "/health",
        method = "GET",
        headers = { ["Accept"] = "application/json" },
        timeout = 15,
    })
    if not res then
        return false, nil, err
    end
    if res.status ~= 200 then
        return false, nil, "Relay returned HTTP " .. tostring(res.status)
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    if not ok then
        return false, nil, "Invalid JSON from relay /health"
    end
    return decoded.ok == true, decoded, nil
end

function M.listQueue(cfg, status, http_client)
    local base = trimTrailingSlash(cfg and cfg.relay_url)
    if base == "" then
        return nil, "Relay URL is not configured."
    end
    local deviceId = (cfg.device_id and cfg.device_id ~= "") and cfg.device_id or "default"
    local url = base .. "/api/v1/queue?device_id=" .. http_mod.urlEncode(deviceId)
    if status and status ~= "" then
        url = url .. "&status=" .. http_mod.urlEncode(status)
    end
    local client = getClient(http_client)
    local res, err = client.request({
        url = url,
        method = "GET",
        headers = buildAuthHeaders(cfg, false),
        timeout = 20,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        return nil, "Relay returned HTTP " .. tostring(res.status) .. ": " .. tostring(res.body or "")
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    if not ok or type(decoded) ~= "table" then
        return nil, "Invalid JSON from relay queue"
    end
    return decoded.items or {}, nil
end

function M.updateItem(cfg, queue_id, patch, http_client)
    local base = trimTrailingSlash(cfg and cfg.relay_url)
    if base == "" then
        return nil, "Relay URL is not configured."
    end
    local client = getClient(http_client)
    local res, err = client.request({
        url = base .. "/api/v1/queue/" .. http_mod.urlEncode(queue_id),
        method = "PATCH",
        headers = buildAuthHeaders(cfg, true),
        body = http_mod.jsonEncode(patch or {}),
        timeout = 20,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        return nil, "Relay returned HTTP " .. tostring(res.status) .. ": " .. tostring(res.body or "")
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    if not ok or type(decoded) ~= "table" then
        return nil, "Invalid JSON from relay PATCH"
    end
    return decoded.item, nil
end

function M.listCatalogs(cfg, http_client)
    local base = trimTrailingSlash(cfg and cfg.relay_url)
    if base == "" then
        return nil, "Relay URL is not configured."
    end
    local deviceId = (cfg.device_id and cfg.device_id ~= "") and cfg.device_id or "default"
    local url = base .. "/api/v1/catalogs?device_id=" .. http_mod.urlEncode(deviceId)
    local client = getClient(http_client)
    local res, err = client.request({
        url = url,
        method = "GET",
        headers = buildAuthHeaders(cfg, false),
        timeout = 20,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        return nil, "Relay returned HTTP " .. tostring(res.status)
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    if not ok or type(decoded) ~= "table" then
        return nil, "Invalid JSON from relay catalogs"
    end
    return decoded.catalogs or {}, nil
end

return M
