-- Lua 5.1 / LuaJIT compatible HTTP, JSON, Base64, and URL helper module for Kompanion.

local M = {}

local B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

function M.base64Encode(data)
    if not data or data == "" then
        return ""
    end
    local out = {}
    local len = #data
    local i = 1
    while i <= len do
        local a = string.byte(data, i) or 0
        local b = string.byte(data, i + 1)
        local c = string.byte(data, i + 2)
        local n = a * 65536 + (b or 0) * 256 + (c or 0)

        local c1 = math.floor(n / 262144) % 64 + 1
        local c2 = math.floor(n / 4096) % 64 + 1
        local c3 = math.floor(n / 64) % 64 + 1
        local c4 = n % 64 + 1

        out[#out + 1] = string.sub(B64_CHARS, c1, c1)
        out[#out + 1] = string.sub(B64_CHARS, c2, c2)
        out[#out + 1] = b and string.sub(B64_CHARS, c3, c3) or "="
        out[#out + 1] = c and string.sub(B64_CHARS, c4, c4) or "="
        i = i + 3
    end
    return table.concat(out)
end

function M.basicAuthHeader(username, password)
    if not username or username == "" then
        return nil
    end
    return "Basic " .. M.base64Encode(tostring(username) .. ":" .. tostring(password or ""))
end

function M.urlEncode(str)
    if not str then return "" end
    return (tostring(str):gsub("([^A-Za-z0-9_.~-])", function(c)
        return string.format("%%%02X", string.byte(c))
    end))
end

function M.urlEncodePath(path)
    if not path then return "" end
    local parts = {}
    for seg in (tostring(path) .. "/"):gmatch("([^/]*)/") do
        parts[#parts + 1] = M.urlEncode(seg)
    end
    return table.concat(parts, "/")
end

function M.xmlUnescape(str)
    if not str then return "" end
    return (tostring(str)
        :gsub("&lt;", "<")
        :gsub("&gt;", ">")
        :gsub("&quot;", '"')
        :gsub("&apos;", "'")
        :gsub("&#x(%x+);", function(h)
            local n = tonumber(h, 16)
            if n and n < 128 then return string.char(n) end
            return ""
        end)
        :gsub("&#(%d+);", function(d)
            local n = tonumber(d, 10)
            if n and n < 128 then return string.char(n) end
            return ""
        end)
        :gsub("&amp;", "&"))
end

-- Minimal JSON encoder/decoder fallback when KOReader's `json` module is not available.
local function jsonEscapeString(s)
    s = s:gsub("\\", "\\\\")
         :gsub('"', '\\"')
         :gsub("\b", "\\b")
         :gsub("\f", "\\f")
         :gsub("\n", "\\n")
         :gsub("\r", "\\r")
         :gsub("\t", "\\t")
         :gsub("[%c]", function(c)
             return string.format("\\u%04x", string.byte(c))
         end)
    return '"' .. s .. '"'
end

local function isArray(tbl)
    local maxIdx = 0
    local count = 0
    for k, _ in pairs(tbl) do
        if type(k) ~= "number" or k < 1 or math.floor(k) ~= k then
            return false, 0
        end
        if k > maxIdx then maxIdx = k end
        count = count + 1
    end
    return maxIdx == count, maxIdx
end

local function fallbackJsonEncode(val)
    local t = type(val)
    if val == nil then
        return "null"
    elseif t == "boolean" then
        return val and "true" or "false"
    elseif t == "number" then
        if val ~= val or val == math.huge or val == -math.huge then
            return "null"
        end
        return tostring(val)
    elseif t == "string" then
        return jsonEscapeString(val)
    elseif t == "table" then
        local arr, maxIdx = isArray(val)
        local parts = {}
        if arr then
            for i = 1, maxIdx do
                parts[#parts + 1] = fallbackJsonEncode(val[i])
            end
            return "[" .. table.concat(parts, ",") .. "]"
        else
            for k, v in pairs(val) do
                if type(k) == "string" then
                    parts[#parts + 1] = jsonEscapeString(k) .. ":" .. fallbackJsonEncode(v)
                end
            end
            return "{" .. table.concat(parts, ",") .. "}"
        end
    end
    error("Cannot JSON-encode type: " .. t)
end

local function codepointToUtf8(cp)
    if cp < 128 then
        return string.char(cp)
    elseif cp < 2048 then
        return string.char(192 + math.floor(cp / 64), 128 + (cp % 64))
    elseif cp < 65536 then
        return string.char(
            224 + math.floor(cp / 4096),
            128 + (math.floor(cp / 64) % 64),
            128 + (cp % 64)
        )
    else
        return string.char(
            240 + math.floor(cp / 262144),
            128 + (math.floor(cp / 4096) % 64),
            128 + (math.floor(cp / 64) % 64),
            128 + (cp % 64)
        )
    end
end

local function fallbackJsonDecode(str)
    if type(str) ~= "string" then
        error("Expected JSON string")
    end
    local pos = 1
    local len = #str

    local function skipWs()
        while pos <= len do
            local b = string.byte(str, pos)
            if b == 32 or b == 9 or b == 10 or b == 13 then
                pos = pos + 1
            else
                break
            end
        end
    end

    local parseValue

    local function parseString()
        pos = pos + 1 -- skip opening quote
        local startPos = pos
        local parts = nil
        while pos <= len do
            local specialPos = string.find(str, '["\\]', pos)
            if not specialPos then
                error("Unterminated JSON string")
            end
            local ch = string.sub(str, specialPos, specialPos)
            if ch == '"' then
                if not parts then
                    local out = string.sub(str, startPos, specialPos - 1)
                    pos = specialPos + 1
                    return out
                end
                if specialPos > pos then
                    parts[#parts + 1] = string.sub(str, pos, specialPos - 1)
                end
                pos = specialPos + 1
                return table.concat(parts)
            else
                if not parts then
                    parts = {}
                end
                if specialPos > pos then
                    parts[#parts + 1] = string.sub(str, pos, specialPos - 1)
                end
                pos = specialPos + 1
                local esc = string.sub(str, pos, pos)
                pos = pos + 1
                if esc == '"' or esc == "\\" or esc == "/" then
                    parts[#parts + 1] = esc
                elseif esc == "b" then
                    parts[#parts + 1] = "\b"
                elseif esc == "f" then
                    parts[#parts + 1] = "\f"
                elseif esc == "n" then
                    parts[#parts + 1] = "\n"
                elseif esc == "r" then
                    parts[#parts + 1] = "\r"
                elseif esc == "t" then
                    parts[#parts + 1] = "\t"
                elseif esc == "u" then
                    local hex = string.sub(str, pos, pos + 3)
                    pos = pos + 4
                    local cp = tonumber(hex, 16)
                    if not cp then error("Invalid unicode escape at " .. pos) end
                    parts[#parts + 1] = codepointToUtf8(cp)
                else
                    error("Invalid escape sequence \\" .. esc)
                end
            end
        end
        error("Unterminated JSON string")
    end

    local function parseNumber()
        local s, e = string.find(str, "^-?%d+%.?%d*[eE]?[+-]?%d*", pos)
        if not s then error("Invalid JSON number at " .. pos) end
        local n = tonumber(string.sub(str, s, e))
        if not n then error("Invalid JSON number at " .. pos) end
        pos = e + 1
        return n
    end

    local function parseArray()
        pos = pos + 1 -- skip [
        local arr = {}
        skipWs()
        if string.sub(str, pos, pos) == "]" then
            pos = pos + 1
            return arr
        end
        while true do
            skipWs()
            arr[#arr + 1] = parseValue()
            skipWs()
            local ch = string.sub(str, pos, pos)
            if ch == "]" then
                pos = pos + 1
                return arr
            elseif ch == "," then
                pos = pos + 1
            else
                error("Expected ',' or ']' at " .. pos)
            end
        end
    end

    local function parseObject()
        pos = pos + 1 -- skip {
        local obj = {}
        skipWs()
        if string.sub(str, pos, pos) == "}" then
            pos = pos + 1
            return obj
        end
        while true do
            skipWs()
            if string.sub(str, pos, pos) ~= '"' then
                error("Expected string key at " .. pos)
            end
            local key = parseString()
            skipWs()
            if string.sub(str, pos, pos) ~= ":" then
                error("Expected ':' at " .. pos)
            end
            pos = pos + 1
            skipWs()
            obj[key] = parseValue()
            skipWs()
            local ch = string.sub(str, pos, pos)
            if ch == "}" then
                pos = pos + 1
                return obj
            elseif ch == "," then
                pos = pos + 1
            else
                error("Expected ',' or '}' at " .. pos)
            end
        end
    end

    parseValue = function()
        skipWs()
        if pos > len then error("Unexpected end of JSON") end
        local ch = string.sub(str, pos, pos)
        if ch == '"' then return parseString()
        elseif ch == "{" then return parseObject()
        elseif ch == "[" then return parseArray()
        elseif ch == "t" and string.sub(str, pos, pos + 3) == "true" then
            pos = pos + 4
            return true
        elseif ch == "f" and string.sub(str, pos, pos + 4) == "false" then
            pos = pos + 5
            return false
        elseif ch == "n" and string.sub(str, pos, pos + 3) == "null" then
            pos = pos + 4
            return nil
        else
            return parseNumber()
        end
    end

    local res = parseValue()
    skipWs()
    return res
end

local koreader_json_checked = false
local koreader_json = nil

local function getKoreaderJson()
    if not koreader_json_checked then
        koreader_json_checked = true
        local ok, mod = pcall(require, "json")
        if ok and mod then
            koreader_json = mod
        end
    end
    return koreader_json
end

function M.jsonEncode(val)
    local kj = getKoreaderJson()
    if kj and kj.encode then
        return kj.encode(val)
    end
    return fallbackJsonEncode(val)
end

function M.jsonDecode(str)
    local kj = getKoreaderJson()
    if kj and kj.decode then
        return kj.decode(str)
    end
    return fallbackJsonDecode(str)
end

function M.splitOrigin(url)
    if not url then return nil end
    local scheme, authority = url:match("^(https?)://([^/%?#]+)")
    if not scheme or not authority then
        return nil
    end
    scheme = scheme:lower()
    authority = authority:lower()
    -- Normalize default ports
    local host, port = authority:match("^([^:]+):(%d+)$")
    if host and port then
        if (scheme == "http" and port == "80") or (scheme == "https" and port == "443") then
            authority = host
        end
    end
    return scheme .. "://" .. authority
end

function M.resolveUrl(baseUrl, href)
    if not href or href == "" then return nil end
    if href:match("^https?://") then
        return href
    end
    local origin = M.splitOrigin(baseUrl)
    if not origin then return nil end
    if href:sub(1, 1) == "/" then
        return origin .. href
    end
    local baseNoQuery = baseUrl:match("^([^%?#]+)") or baseUrl
    local baseDir = baseNoQuery:match("^(.*)/[^/]*$") or origin
    return baseDir .. "/" .. href
end

local function normalizeHeaders(headers)
    local out = {}
    if type(headers) ~= "table" then return out end
    for k, v in pairs(headers) do
        out[tostring(k):lower()] = tostring(v)
    end
    return out
end

local function isRedirect(code)
    return code == 301 or code == 302 or code == 303 or code == 307 or code == 308
end

local DEFAULT_MAX_RESPONSE_BYTES = 512 * 1024

function M.newClient(opts)
    opts = opts or {}
    local userAgent = opts.user_agent or "Kompanion-KOReader/1.4.0"
    local maxRedirects = opts.max_redirects or 5
    local customRequestFn = opts.request_fn

    local client = {}

    local function performSingleRequest(reqOpts)
        local maxBytes = reqOpts.max_bytes or DEFAULT_MAX_RESPONSE_BYTES

        if customRequestFn then
            local res, err = customRequestFn(reqOpts)
            if not res then
                return nil, err
            end
            if not reqOpts.sink and type(res.body) == "string" and #res.body > maxBytes then
                res.body = nil
                return nil, "Response exceeded memory limit (" .. tostring(maxBytes) .. " bytes)"
            end
            return res, nil
        end

        local okHttp, socketHttp = pcall(require, "socket.http")
        local okHttps, sslHttps = pcall(require, "ssl.https")
        local okLtn12, ltn12 = pcall(require, "ltn12")
        if not okHttp or not okLtn12 then
            return nil, "LuaSocket is not available"
        end

        local isHttps = reqOpts.url:sub(1, 8):lower() == "https://"
        local transport = isHttps and (okHttps and sslHttps or nil) or socketHttp
        if not transport then
            return nil, "HTTPS transport (ssl.https) is not available"
        end

        local headers = {}
        for k, v in pairs(reqOpts.headers or {}) do
            headers[k] = v
        end
        headers["User-Agent"] = headers["User-Agent"] or userAgent

        local source = nil
        if reqOpts.body then
            headers["Content-Length"] = tostring(#reqOpts.body)
            source = ltn12.source.string(reqOpts.body)
        end

        local responseChunks = nil
        local sink = reqOpts.sink
        if not sink then
            responseChunks = {}
            local totalBytes = 0
            sink = function(chunk, err)
                if chunk then
                    totalBytes = totalBytes + #chunk
                    if totalBytes > maxBytes then
                        responseChunks = nil
                        return nil, "Response exceeded memory limit (" .. tostring(maxBytes) .. " bytes)"
                    end
                    responseChunks[#responseChunks + 1] = chunk
                elseif err then
                    return nil, err
                end
                return 1
            end
        end

        if transport.TIMEOUT == nil and socketHttp.TIMEOUT then
            socketHttp.TIMEOUT = reqOpts.timeout or 30
        end

        local ok, code, respHeaders, statusLine = transport.request({
            url = reqOpts.url,
            method = reqOpts.method or "GET",
            headers = headers,
            source = source,
            sink = sink,
            redirect = false,
            timeout = reqOpts.timeout or 30,
        })

        if not ok then
            responseChunks = nil
            return nil, tostring(code or "network error")
        end

        local bodyStr = responseChunks and table.concat(responseChunks) or nil
        responseChunks = nil
        return {
            status = tonumber(code) or 0,
            headers = normalizeHeaders(respHeaders),
            body = bodyStr,
            status_line = statusLine,
        }
    end

    function client.request(reqOpts)
        local currentUrl = reqOpts.url
        local currentMethod = (reqOpts.method or "GET"):upper()
        local currentBody = reqOpts.body
        local currentHeaders = {}
        for k, v in pairs(reqOpts.headers or {}) do
            currentHeaders[k] = v
        end

        local initialOrigin = M.splitOrigin(currentUrl)
        local hops = 0

        while true do
            local activeSink = reqOpts.sink
            if reqOpts.sink_factory then
                activeSink = reqOpts.sink_factory()
            end
            local res, err = performSingleRequest({
                url = currentUrl,
                method = currentMethod,
                headers = currentHeaders,
                body = currentBody,
                sink = activeSink,
                timeout = reqOpts.timeout,
                max_bytes = reqOpts.max_bytes,
            })
            if not res then
                return nil, err
            end

            local code = tonumber(res.status) or 0
            local respHeaders = normalizeHeaders(res.headers)
            local location = respHeaders["location"]

            if reqOpts.follow_redirects ~= false and isRedirect(code) and location and hops < maxRedirects then
                hops = hops + 1
                local nextUrl = M.resolveUrl(currentUrl, location)
                if not nextUrl then
                    return nil, "Invalid redirect Location header"
                end
                -- Strip Authorization header when redirecting to a different origin
                if M.splitOrigin(nextUrl) ~= initialOrigin then
                    for k, _ in pairs(currentHeaders) do
                        if k:lower() == "authorization" then
                            currentHeaders[k] = nil
                        end
                    end
                end
                if code == 303 or ((code == 301 or code == 302) and currentMethod == "POST") then
                    currentMethod = "GET"
                    currentBody = nil
                end
                currentUrl = nextUrl
            else
                res.headers = respHeaders
                res.final_url = currentUrl
                return res
            end
        end
    end

    -- opts (optional): { timeout = seconds, max_bytes = cap for non-streamed fallback }
    function client.downloadToFile(url, targetPath, headers, opts)
        opts = opts or {}
        local okLtn12, ltn12 = pcall(require, "ltn12")
        local useStream = okLtn12 and ltn12 and not customRequestFn
        local currentFile = nil
        local bytesWritten = 0

        local function closeCurrent()
            if currentFile then
                currentFile:close()
                currentFile = nil
            end
        end

        local sinkFactory = nil
        if useStream then
            sinkFactory = function()
                closeCurrent()
                bytesWritten = 0
                local sinceFlush = 0
                local f, openErr = io.open(targetPath, "wb")
                if not f then
                    return function() return nil, "Failed to open output file: " .. tostring(openErr) end
                end
                currentFile = f
                return function(chunk, err)
                    if chunk then
                        local chunkLen = #chunk
                        bytesWritten = bytesWritten + chunkLen
                        sinceFlush = sinceFlush + chunkLen
                        local wOk, wErr = f:write(chunk)
                        if not wOk then return nil, wErr end
                        if sinceFlush >= 65536 then
                            f:flush()
                            collectgarbage("step", 8)
                            sinceFlush = 0
                        end
                    elseif err then
                        return nil, err
                    end
                    return 1
                end
            end
        end

        local res, reqErr = client.request({
            url = url,
            method = "GET",
            headers = headers or {},
            sink_factory = sinkFactory,
            follow_redirects = true,
            timeout = opts.timeout or 60,
            max_bytes = opts.max_bytes,
        })

        if not res then
            closeCurrent()
            os.remove(targetPath)
            collectgarbage("step", 16)
            return false, nil, reqErr
        end

        if not useStream then
            local f, openErr = io.open(targetPath, "wb")
            if not f then
                res.body = nil
                return false, nil, "Failed to open output file: " .. tostring(openErr)
            end
            if res.body then
                f:write(res.body)
                bytesWritten = #res.body
            end
            f:close()
        else
            closeCurrent()
        end

        res.body = nil
        res.bytes_written = bytesWritten
        collectgarbage("step", 16)

        if res.status ~= 200 then
            os.remove(targetPath)
            return false, res, "HTTP " .. tostring(res.status)
        end
        if bytesWritten == 0 then
            os.remove(targetPath)
            return false, res, "Downloaded file was empty"
        end
        return true, res, nil
    end

    return client
end

return M
