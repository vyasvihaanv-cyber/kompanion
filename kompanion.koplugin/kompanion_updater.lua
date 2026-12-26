-- Kompanion in-plugin self-updater (Lua 5.1 / LuaJIT compatible).
--
-- Flow:
--   1. checkLatest(): GET GitHub "releases/latest" for the Kompanion repo
--      and compare its tag with the installed _meta.lua version.
--   2. listReleaseFiles(): GET the repo "contents" listing of
--      kompanion.koplugin at that tag (top-level *.lua files only).
--   3. installFiles(): stream each file to <plugin>/<name>.new, verify the
--      byte size matches GitHub's listing and that the file compiles, then
--      swap them into place (backing up the old files) and roll back if
--      anything fails.
--
-- Memory: responses are capped (256 KB), files are streamed to disk, and no
-- shell commands are spawned.

local http_mod = require("kompanion_http")

local M = {}

M.REPO = "vyasvihaanv-cyber/kompanion"
M.PLUGIN_SUBDIR = "kompanion.koplugin"
M.API_BASE = "https://api.github.com/repos/" .. M.REPO
M.RAW_PREFIX = "https://raw.githubusercontent.com/" .. M.REPO .. "/"
M.MAX_FILE_BYTES = 1024 * 1024
M.MAX_FILES = 32

local API_HEADERS = {
    ["Accept"] = "application/vnd.github+json",
    ["X-GitHub-Api-Version"] = "2022-11-28",
}

function M.parseVersion(v)
    if type(v) ~= "string" then return nil end
    local maj, min, patch = v:match("^v?(%d+)%.(%d+)%.?(%d*)")
    if not maj then return nil end
    return { tonumber(maj), tonumber(min), tonumber(patch ~= "" and patch or "0") }
end

-- Returns 1 if a > b, -1 if a < b, 0 if equal or unparseable.
function M.compareVersions(a, b)
    local pa, pb = M.parseVersion(a), M.parseVersion(b)
    if not pa or not pb then return 0 end
    for i = 1, 3 do
        if pa[i] > pb[i] then return 1 end
        if pa[i] < pb[i] then return -1 end
    end
    return 0
end

-- Reads the version string from _meta.lua as text (avoids loading gettext).
function M.currentVersion(pluginDir)
    local f = io.open((pluginDir or ".") .. "/_meta.lua", "rb")
    if not f then return "0.0.0" end
    local text = f:read("*a") or ""
    f:close()
    return text:match('version%s*=%s*"([^"]+)"') or "0.0.0"
end

local function apiError(res, err, what)
    if not res then
        return what .. " failed: " .. tostring(err)
    end
    if res.status == 403 or res.status == 429 then
        return "GitHub rate limit reached. Please try again in an hour."
    end
    return what .. " returned HTTP " .. tostring(res.status)
end

-- Returns { version = "1.3.0", tag = "v1.3.0", notes = "..." } or nil, err
function M.checkLatest(client)
    local res, err = client.request({
        url = M.API_BASE .. "/releases/latest",
        method = "GET",
        headers = API_HEADERS,
        timeout = 20,
        max_bytes = 256 * 1024,
    })
    if not res or res.status ~= 200 then
        return nil, apiError(res, err, "Update check")
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "")
    res = nil
    if not ok or type(decoded) ~= "table" or type(decoded.tag_name) ~= "string" then
        return nil, "Invalid release information from GitHub"
    end
    local tag = decoded.tag_name
    if not tag:match("^v?%d+%.%d+[%.%d]*$") or decoded.draft == true or decoded.prerelease == true then
        return nil, "Latest release tag is not a stable version: " .. tag
    end
    local notes = type(decoded.body) == "string" and decoded.body:sub(1, 400) or ""
    decoded = nil
    collectgarbage("step", 32)
    return { version = (tag:gsub("^v", "")), tag = tag, notes = notes }
end

-- Returns list of { name, size, url } for top-level plugin *.lua files.
function M.listReleaseFiles(client, tag)
    if type(tag) ~= "string" or not tag:match("^v?%d+%.%d+[%.%d]*$") then
        return nil, "Invalid release tag"
    end
    local res, err = client.request({
        url = M.API_BASE .. "/contents/" .. M.PLUGIN_SUBDIR .. "?ref=" .. http_mod.urlEncode(tag),
        method = "GET",
        headers = API_HEADERS,
        timeout = 20,
        max_bytes = 256 * 1024,
    })
    if not res or res.status ~= 200 then
        return nil, apiError(res, err, "Listing update files")
    end
    local ok, decoded = pcall(http_mod.jsonDecode, res.body or "")
    res = nil
    if not ok or type(decoded) ~= "table" then
        return nil, "Invalid file listing from GitHub"
    end

    local expectedPrefix = M.RAW_PREFIX .. tag .. "/" .. M.PLUGIN_SUBDIR .. "/"
    local files = {}
    local hasMain, hasMeta = false, false
    for _, entry in ipairs(decoded) do
        local name = entry.name
        if entry.type == "file" and type(name) == "string" and name:match("^[%w_%-]+%.lua$") then
            local url = entry.download_url
            local size = tonumber(entry.size)
            if type(url) ~= "string" or url ~= expectedPrefix .. name then
                return nil, "Unexpected download location for " .. name
            end
            if not size or size <= 0 or size > M.MAX_FILE_BYTES then
                return nil, "Unexpected file size for " .. name
            end
            files[#files + 1] = { name = name, size = size, url = url }
            if name == "main.lua" then hasMain = true end
            if name == "_meta.lua" then hasMeta = true end
        end
    end
    decoded = nil
    collectgarbage("step", 32)
    if not hasMain or not hasMeta then
        return nil, "Release is missing main.lua or _meta.lua"
    end
    if #files > M.MAX_FILES then
        return nil, "Release contains too many files"
    end
    return files
end

local function fileExists(path)
    local f = io.open(path, "rb")
    if f then f:close() return true end
    return false
end

-- Staged files live next to the installed ones as "<name>.new" so no extra
-- directory (or LuaFileSystem) is needed; KOReader only loads main.lua.
local function stagePathFor(pluginDir, file)
    return pluginDir .. "/" .. file.name .. ".new"
end

local function removeStaged(pluginDir, files)
    for _, file in ipairs(files) do
        os.remove(stagePathFor(pluginDir, file))
    end
end

-- Downloads, verifies, and installs files into pluginDir. Returns true or nil, err.
function M.installFiles(client, pluginDir, files)
    if type(files) ~= "table" or #files == 0 then
        return nil, "No files to install"
    end

    -- 1. Stage + verify every file before touching the installed plugin.
    for _, file in ipairs(files) do
        local stagePath = stagePathFor(pluginDir, file)
        local ok, res, dlErr = client.downloadToFile(file.url, stagePath, {}, {
            timeout = 60,
            max_bytes = M.MAX_FILE_BYTES,
        })
        local written = res and res.bytes_written
        res = nil
        if not ok then
            removeStaged(pluginDir, files)
            return nil, "Download failed for " .. file.name .. ": " .. tostring(dlErr)
        end
        if written ~= file.size then
            removeStaged(pluginDir, files)
            return nil, "Size mismatch for " .. file.name
        end
        local chunk, compileErr = loadfile(stagePath)
        chunk = nil
        if compileErr then
            removeStaged(pluginDir, files)
            return nil, "Downloaded " .. file.name .. " is not valid Lua"
        end
        collectgarbage("step", 16)
    end

    -- 2. Swap into place, keeping .bak copies for rollback.
    local done = {}
    local swapErr = nil
    for _, file in ipairs(files) do
        local target = pluginDir .. "/" .. file.name
        local backup = target .. ".bak"
        local hadOld = fileExists(target)
        os.remove(backup)
        if hadOld then
            local okBak, bakErr = os.rename(target, backup)
            if not okBak then
                swapErr = "Could not back up " .. file.name .. ": " .. tostring(bakErr)
                break
            end
        end
        local okMv, mvErr = os.rename(stagePathFor(pluginDir, file), target)
        done[#done + 1] = { target = target, backup = backup, hadOld = hadOld }
        if not okMv then
            swapErr = "Could not install " .. file.name .. ": " .. tostring(mvErr)
            break
        end
    end

    if swapErr then
        for i = #done, 1, -1 do
            local d = done[i]
            if d.hadOld then
                os.remove(d.target)
                os.rename(d.backup, d.target)
            else
                os.remove(d.target)
            end
        end
        removeStaged(pluginDir, files)
        return nil, swapErr .. " (previous version restored)"
    end

    for _, d in ipairs(done) do
        os.remove(d.backup)
    end
    removeStaged(pluginDir, files)
    collectgarbage("collect")
    return true
end

return M
