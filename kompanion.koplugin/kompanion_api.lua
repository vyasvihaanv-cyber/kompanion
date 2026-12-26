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
        max_bytes = 256 * 1024,
    })
    if not res then
        return false, nil, err
    end
    if res.status ~= 200 then
        res.body = nil
        return false, nil, "Relay returned HTTP " .. tostring(res.status)
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    res.body = nil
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
        max_bytes = 512 * 1024,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        local snippet = tostring(res.body or ""):sub(1, 200)
        res.body = nil
        return nil, "Relay returned HTTP " .. tostring(res.status) .. ": " .. snippet
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    res.body = nil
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
        max_bytes = 256 * 1024,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        local snippet = tostring(res.body or ""):sub(1, 200)
        res.body = nil
        return nil, "Relay returned HTTP " .. tostring(res.status) .. ": " .. snippet
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    res.body = nil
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
        max_bytes = 256 * 1024,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        res.body = nil
        return nil, "Relay returned HTTP " .. tostring(res.status)
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    res.body = nil
    if not ok or type(decoded) ~= "table" then
        return nil, "Invalid JSON from relay catalogs"
    end
    return decoded.catalogs or {}, nil
end

function M.claimPairCode(cfg, code, device_label, http_client)
    local base = trimTrailingSlash(cfg and cfg.relay_url)
    if base == "" then
        return nil, "Relay URL is not configured."
    end
    local cleaned = tostring(code or ""):gsub("[%s%-]+", "")
    if not cleaned:match("^%d%d%d%d%d%d$") then
        return nil, "Please enter a valid 6-digit code."
    end
    local client = getClient(http_client)
    local res, err = client.request({
        url = base .. "/api/v1/pair/claim",
        method = "POST",
        headers = {
            ["Accept"] = "application/json",
            ["Content-Type"] = "application/json",
        },
        body = http_mod.jsonEncode({
            code = cleaned,
            device_label = device_label or "kindle",
        }),
        timeout = 20,
        max_bytes = 256 * 1024,
    })
    if not res then
        return nil, err
    end
    if res.status ~= 200 then
        local msg = "Relay returned HTTP " .. tostring(res.status)
        local okErr, parsedErr = pcall(http_mod.jsonDecode, res.body or "{}")
        res.body = nil
        if okErr and type(parsedErr) == "table" and parsedErr.error then
            msg = tostring(parsedErr.error)
        end
        return nil, msg
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
    res.body = nil
    if not ok or type(decoded) ~= "table" or not decoded.sync_key then
        return nil, "Invalid pairing response from relay"
    end
    return decoded, nil
end

return M
