-- Kompanion ID-to-download-URL resolver and downloader (Lua 5.1 / LuaJIT compatible).
-- Supports ONLY: gutenberg, standard_ebooks, internet_archive, wikisource, oapen,
-- generic OPDS 1.2 catalogs, and "url" (a user-supplied public direct download
-- link; the real format is detected from the file's magic bytes).

local http_mod = require("kompanion_http")

local M = {}

local function hasDotDot(str)
    if not str then return false end
    local decoded = str:gsub("%%(%x%x)", function(h)
        return string.char(tonumber(h, 16))
    end)
    for seg in (decoded .. "/"):gmatch("([^/\\]*)[/\\]") do
        if seg == ".." then
            return true
        end
    end
    return false
end

M.MAX_URL_LENGTH = 2048

-- Direct download links: http(s) only, no whitespace/control chars, no user:pass@.
function M.validateDirectUrl(url)
    if type(url) ~= "string" or url == "" or #url > M.MAX_URL_LENGTH then
        return false, "Direct link must be 1-" .. M.MAX_URL_LENGTH .. " characters"
    end
    if url:find("[%s%c]") then
        return false, "Direct link contains spaces or control characters"
    end
    local rest = url:match("^[Hh][Tt][Tt][Pp][Ss]?://(.+)$")
    if not rest then
        return false, "Direct link must start with http:// or https://"
    end
    local host = rest:match("^([^/?#]+)")
    if not host or host:find("@", 1, true) then
        return false, "Direct link has an invalid host"
    end
    return true
end

function M.validateBookId(source, book_id)
    if type(source) ~= "string" or type(book_id) ~= "string" then
        return false, "Source and book_id must be strings"
    end
    if source == "url" then
        return M.validateDirectUrl(book_id)
    end
    if book_id == "" or #book_id > 256 then
        return false, "book_id must be non-empty and <= 256 chars"
    end
    if book_id:find("[%c]") or hasDotDot(book_id) then
        return false, "book_id contains control characters or path traversal"
    end

    if source == "gutenberg" then
        if not book_id:match("^%d+$") then
            return false, "Gutenberg book_id must be numeric"
        end
        return true
    elseif source == "standard_ebooks" then
        if not book_id:match("^[a-z0-9-]+/[a-z0-9-]+") or not book_id:match("^[a-z0-9/-]+$") then
            return false, "Standard Ebooks book_id must be a slug like author/title"
        end
        if book_id:sub(1, 1) == "/" or book_id:sub(-1) == "/" or book_id:find("//", 1, true) then
            return false, "Invalid Standard Ebooks slug"
        end
        return true
    elseif source == "internet_archive" then
        if not book_id:match("^[A-Za-z0-9._-]+$") then
            return false, "Internet Archive book_id contains invalid characters"
        end
        return true
    elseif source == "opds" then
        return true
    elseif source == "wikisource" then
        local lang, title = book_id:match("^([a-z][a-z%-]+):(.+)$")
        if not lang or #lang > 12 then
            return false, "Wikisource book_id must look like en:Page_title"
        end
        if title:find("[%s#<>%[%]{}|]") then
            return false, "Wikisource page title contains invalid characters"
        end
        return true
    elseif source == "oapen" then
        local h = "[0-9a-f]"
        local uuidPat = "^" .. h:rep(8) .. "%-" .. h:rep(4) .. "%-" .. h:rep(4) .. "%-" .. h:rep(4) .. "%-" .. h:rep(12) .. "$"
        if not book_id:match(uuidPat) then
            return false, "OAPEN book_id must be a lowercase bitstream UUID"
        end
        return true
    else
        return false, "Unsupported source: " .. tostring(source)
    end
end

M.BOOK_EXTENSIONS = {
    epub = true, pdf = true, mobi = true, azw3 = true, fb2 = true, djvu = true, cbz = true,
}

-- Small, dependency-free 32-bit string hash (used for stable link filenames).
function M.shortHash(str)
    local h = 5381
    for i = 1, #str do
        h = (h * 33 + str:byte(i)) % 4294967296
    end
    return string.format("%08x", h)
end

local function urlDecode(s)
    return (s:gsub("%%(%x%x)", function(hx) return string.char(tonumber(hx, 16)) end))
end

-- Filename from a Content-Disposition header, if any.
function M.dispositionFilename(header)
    if type(header) ~= "string" or header == "" then return nil end
    local star = header:match("[Ff][Ii][Ll][Ee][Nn][Aa][Mm][Ee]%*%s*=%s*[^']*'[^']*'([^;]+)")
    if star then return urlDecode(star:gsub("%s+$", "")) end
    local quoted = header:match('[Ff][Ii][Ll][Ee][Nn][Aa][Mm][Ee]%s*=%s*"([^"]+)"')
    if quoted then return quoted end
    local bare = header:match("[Ff][Ii][Ll][Ee][Nn][Aa][Mm][Ee]%s*=%s*([^;%s]+)")
    return bare
end

local function extOf(name)
    if type(name) ~= "string" then return nil end
    local ext = name:match("%.([%w]+)$")
    return ext and ext:lower() or nil
end

-- Extension hint from Content-Disposition filename, else the URL path.
function M.linkExtHint(url, disposition)
    local fromDisp = extOf(M.dispositionFilename(disposition))
    if fromDisp then return fromDisp end
    local path = (url or ""):gsub("[?#].*$", "")
    return extOf(urlDecode(path:match("([^/]*)$") or ""))
end

-- Detects the real book format from the first bytes of a downloaded file.
-- Returns ext or nil, reason. Hints only break ties (e.g. ZIP-based formats).
function M.detectBookFormat(path, extHint, contentType)
    local f = io.open(path, "rb")
    if not f then return nil, "Downloaded file is missing" end
    local head = f:read(4096) or ""
    f:close()
    extHint = extHint or ""
    contentType = (contentType or ""):lower()

    if head:sub(1, 1024):find("%PDF-", 1, true) then
        return "pdf"
    end
    if head:sub(1, 4) == "PK\003\004" then
        if head:find("mimetypeapplication/epub+zip", 1, true)
            or extHint == "epub" or contentType:find("epub", 1, true) then
            return "epub"
        end
        if extHint == "cbz" then
            return "cbz"
        end
        return nil, "Link is a ZIP archive, not an EPUB"
    end
    if head:sub(61, 68) == "BOOKMOBI" then
        return (extHint == "azw3") and "azw3" or "mobi"
    end
    if head:sub(1, 8) == "AT&TFORM" then
        return "djvu"
    end
    if head:find("<FictionBook", 1, true) then
        return "fb2"
    end
    local lower = head:sub(1, 512):lower():gsub("^%s+", "")
    if lower:sub(1, 9) == "<!doctype" or lower:sub(1, 5) == "<html" then
        return nil, "Link opened a web page, not a book file. Use a direct download link."
    end
    return nil, "Link did not return an EPUB, PDF, MOBI/AZW3, FB2, DJVU or CBZ file"
end

function M.sanitizeFilename(author, title, book_id, ext)
    local function clean(s)
        s = tostring(s or "")
        s = s:gsub('[\\/:%*%?"<>|%c]', " ")
        s = s:gsub("%s+", " ")
        s = s:gsub("^%s+", ""):gsub("%s+$", "")
        return s
    end

    local cleanAuthor = clean(author)
    local cleanTitle = clean(title)
    local cleanId = clean(book_id):gsub("[^A-Za-z0-9._-]", "_")
    local cleanExt = clean(ext or "epub"):lower()
    if not M.BOOK_EXTENSIONS[cleanExt] then
        cleanExt = "epub"
    end

    if cleanTitle == "" then cleanTitle = "book" end
    if #cleanId > 32 then cleanId = cleanId:sub(1, 32) end

    local stem
    if cleanAuthor ~= "" then
        stem = cleanAuthor .. " - " .. cleanTitle
    else
        stem = cleanTitle
    end

    local suffix = cleanId ~= "" and (" [" .. cleanId .. "]") or ""
    local maxStemLen = 140 - #suffix - #cleanExt - 1
    if #stem > maxStemLen then
        stem = stem:sub(1, maxStemLen):gsub("%s+$", "")
    end

    return stem .. suffix .. "." .. cleanExt
end

local function findCatalog(catalogs, catalog_id)
    if type(catalogs) ~= "table" or not catalog_id then
        return nil
    end
    for _, cat in ipairs(catalogs) do
        if cat.id == catalog_id then
            return cat
        end
    end
    return nil
end

local function pickBestIaFile(files, preferredFormat)
    local formatPref = (preferredFormat or "epub"):lower()
    local bestEpub, bestEpubScore = nil, -1
    local bestPdf, bestPdfScore = nil, -1

    for _, entry in ipairs(files or {}) do
        local name = entry.name
        if type(name) == "string" and name ~= "" and not hasDotDot(name) then
            local lower = name:lower()
            local fmt = tostring(entry.format or ""):lower()
            local isEncrypted = lower:find("encrypted", 1, true) ~= nil
            local isSample = lower:find("_sample", 1, true) ~= nil

            if not isEncrypted and not isSample then
                if lower:match("%.epub$") or fmt:find("epub", 1, true) then
                    local score = 10
                    if fmt == "epub" then score = score + 5 end
                    if lower:find("_noimages", 1, true) then score = score - 1 end
                    if score > bestEpubScore then
                        bestEpub = name
                        bestEpubScore = score
                    end
                elseif lower:match("%.pdf$") or fmt:find("pdf", 1, true) then
                    local score = 10
                    if lower:find("_text%.pdf$") then score = score - 2 end
                    if lower:find("_bw%.pdf$") then score = score - 1 end
                    if score > bestPdfScore then
                        bestPdf = name
                        bestPdfScore = score
                    end
                end
            end
        end
    end

    if formatPref == "pdf" then
        if bestPdf then return bestPdf, "pdf" end
        if bestEpub then return bestEpub, "epub" end
    else
        if bestEpub then return bestEpub, "epub" end
        if bestPdf then return bestPdf, "pdf" end
    end
    return nil, nil
end

local function parseAttr(tag, attrName)
    local pattern1 = attrName .. '%s*=%s*"([^"]*)"'
    local pattern2 = attrName .. "%s*=%s*'([^']*)'"
    local val = tag:match(pattern1) or tag:match(pattern2)
    return val and http_mod.xmlUnescape(val) or nil
end

local function extractOpdsAcquisitionFromFeed(xml, targetBookId, preferredFormat)
    local wantPdf = (preferredFormat or "epub"):lower() == "pdf"
    local wantMime = wantPdf and "application/pdf" or "application/epub+zip"
    local altMime = wantPdf and "application/epub+zip" or "application/pdf"

    for entry in (xml or ""):gmatch("<entry[%s>](.-)</entry>") do
        local idRaw = entry:match("<id[^>]*>(.-)</id>")
        local idVal = idRaw and http_mod.xmlUnescape(idRaw:gsub("^%s+", ""):gsub("%s+$", "")) or ""
        if idVal == targetBookId then
            local preferredHref, preferredExt = nil, nil
            local altHref, altExt = nil, nil

            for linkTag in entry:gmatch("<link%s[^>]->") do
                local rel = (parseAttr(linkTag, "rel") or ""):lower()
                local mime = (parseAttr(linkTag, "type") or ""):lower()
                local href = parseAttr(linkTag, "href")
                if href and rel:find("http://opds%-spec%.org/acquisition") then
                    if mime:find(wantMime, 1, true) then
                        preferredHref = href
                        preferredExt = wantPdf and "pdf" or "epub"
                        break
                    elseif mime:find(altMime, 1, true) then
                        altHref = href
                        altExt = wantPdf and "epub" or "pdf"
                    end
                end
            end

            if preferredHref then return preferredHref, preferredExt end
            if altHref then return altHref, altExt end
        end
    end
    return nil, nil
end

function M.resolveDownloadCandidates(item, catalogs, http_client)
    local source = item and item.source
    local bookId = item and item.book_id
    local format = (item and item.format or "epub"):lower()

    local valid, valErr = M.validateBookId(source, bookId)
    if not valid then
        return nil, valErr
    end

    local candidates = {}

    if source == "gutenberg" then
        local ext = "epub"
        candidates[#candidates + 1] = {
            url = "https://www.gutenberg.org/ebooks/" .. bookId .. ".epub3.images",
            ext = ext,
            headers = {},
        }
        candidates[#candidates + 1] = {
            url = "https://www.gutenberg.org/ebooks/" .. bookId .. ".epub.noimages",
            ext = ext,
            headers = {},
        }
        candidates[#candidates + 1] = {
            url = "https://www.gutenberg.org/cache/epub/" .. bookId .. "/pg" .. bookId .. ".epub",
            ext = ext,
            headers = {},
        }
        return candidates, nil
    end

    if source == "standard_ebooks" then
        local underscored = bookId:gsub("/", "_")
        candidates[#candidates + 1] = {
            url = "https://standardebooks.org/ebooks/" .. bookId .. "/downloads/" .. underscored .. ".epub?source=download",
            ext = "epub",
            headers = {},
        }
        candidates[#candidates + 1] = {
            url = "https://standardebooks.org/ebooks/" .. bookId .. "/downloads/" .. underscored .. ".epub",
            ext = "epub",
            headers = {},
        }
        return candidates, nil
    end

    if source == "internet_archive" then
        if not http_client then
            return nil, "HTTP client required to resolve Internet Archive metadata"
        end
        local metaUrl = "https://archive.org/metadata/" .. http_mod.urlEncode(bookId) .. "/files"
        local res, err = http_client.request({
            url = metaUrl,
            method = "GET",
            headers = { ["Accept"] = "application/json" },
            timeout = 25,
            max_bytes = 1024 * 1024,
        })
        if not res then
            return nil, "Internet Archive metadata lookup failed: " .. tostring(err)
        end
        if res.status ~= 200 then
            local status = res.status
            res = nil
            return nil, "Internet Archive metadata returned HTTP " .. tostring(status)
        end
        local ok, decoded = pcall(http_mod.jsonDecode, res.body or "{}")
        res.body = nil
        if not ok or type(decoded) ~= "table" then
            decoded = nil
            res = nil
            collectgarbage("step", 32)
            return nil, "Invalid JSON from Internet Archive metadata"
        end
        local bestFile, bestExt = pickBestIaFile(decoded.result, format)
        decoded = nil
        res = nil
        collectgarbage("step", 32)
        if not bestFile then
            return nil, "No downloadable public EPUB or PDF found for Internet Archive ID " .. bookId
        end
        candidates[#candidates + 1] = {
            url = "https://archive.org/download/" .. http_mod.urlEncode(bookId) .. "/" .. http_mod.urlEncodePath(bestFile),
            ext = bestExt,
            headers = {},
        }
        return candidates, nil
    end

    if source == "url" then
        candidates[#candidates + 1] = {
            url = bookId,
            ext = nil,
            headers = { ["Accept"] = "application/epub+zip,application/pdf,application/octet-stream;q=0.9,*/*;q=0.5" },
            timeout = 180,
            sniff = true,
            file_id = "link-" .. M.shortHash(bookId),
        }
        return candidates, nil
    end

    if source == "wikisource" then
        local lang, title = bookId:match("^([a-z][a-z%-]+):(.+)$")
        candidates[#candidates + 1] = {
            url = "https://ws-export.wmcloud.org/?format=epub-3&lang=" .. lang .. "&page=" .. http_mod.urlEncode(title),
            ext = "epub",
            headers = {},
            timeout = 180,
        }
        return candidates, nil
    end

    if source == "oapen" then
        local ext = (format == "pdf") and "pdf" or "epub"
        candidates[#candidates + 1] = {
            url = "https://library.oapen.org/rest/bitstreams/" .. bookId .. "/retrieve",
            ext = ext,
            headers = {},
            timeout = 120,
        }
        return candidates, nil
    end

    if source == "opds" then
        local catalog = findCatalog(catalogs, item.catalog_id)
        if not catalog then
            return nil, "OPDS catalog not found: " .. tostring(item.catalog_id)
        end
        if not catalog.base_url or not catalog.base_url:match("^https?://") then
            return nil, "Invalid OPDS catalog base_url"
        end
        local baseOrigin = http_mod.splitOrigin(catalog.base_url)
        local headers = {}
        local auth = http_mod.basicAuthHeader(catalog.username, catalog.password)
        if auth then
            headers["Authorization"] = auth
        end

        local acqPath = item.acquisition_path
        local chosenExt = format

        if acqPath and acqPath ~= "" then
            if hasDotDot(acqPath) then
                return nil, "OPDS acquisition_path contains path traversal"
            end
            local resolved = http_mod.resolveUrl(catalog.base_url, acqPath)
            if not resolved or http_mod.splitOrigin(resolved) ~= baseOrigin then
                return nil, "Refusing OPDS download outside configured catalog origin"
            end
            candidates[#candidates + 1] = {
                url = resolved,
                ext = chosenExt,
                headers = headers,
            }
            return candidates, nil
        end

        if not http_client then
            return nil, "HTTP client required to look up OPDS entry"
        end

        local feedUrl = catalog.base_url
        if catalog.search_url and catalog.search_url ~= "" then
            local searchResolved = catalog.search_url:gsub("{searchTerms}", http_mod.urlEncode(item.title or bookId))
            if http_mod.splitOrigin(searchResolved) == baseOrigin then
                feedUrl = searchResolved
            end
        end

        local res, err = http_client.request({
            url = feedUrl,
            method = "GET",
            headers = headers,
            timeout = 25,
            max_bytes = 512 * 1024,
        })
        if not res then
            return nil, "OPDS feed lookup failed: " .. tostring(err)
        end
        if res.status ~= 200 then
            local status = res.status
            res = nil
            return nil, "OPDS feed returned HTTP " .. tostring(status)
        end
        local foundHref, foundExt = extractOpdsAcquisitionFromFeed(res.body, bookId, format)
        res = nil
        collectgarbage("step", 32)
        if not foundHref then
            return nil, "Could not find acquisition link for OPDS book_id " .. bookId
        end
        local resolved = http_mod.resolveUrl(catalog.base_url, foundHref)
        if not resolved or http_mod.splitOrigin(resolved) ~= baseOrigin then
            return nil, "Refusing OPDS download outside configured catalog origin"
        end
        candidates[#candidates + 1] = {
            url = resolved,
            ext = foundExt or chosenExt,
            headers = headers,
        }
        return candidates, nil
    end

    return nil, "Unsupported source: " .. tostring(source)
end

local function resolveStandardEbooksHtmlFallback(bookId, http_client)
    if not http_client then
        return nil
    end
    local pageRes = http_client.request({
        url = "https://standardebooks.org/ebooks/" .. bookId,
        method = "GET",
        headers = { ["Accept"] = "text/html" },
        timeout = 20,
        max_bytes = 256 * 1024,
    })
    local candidate = nil
    if pageRes and pageRes.status == 200 and pageRes.body then
        local href = pageRes.body:match('href="(/ebooks/[^"]+%.epub[^"]*)"')
        if href then
            local resolved = http_mod.resolveUrl("https://standardebooks.org/ebooks/" .. bookId, http_mod.xmlUnescape(href))
            if resolved and http_mod.splitOrigin(resolved) == "https://standardebooks.org" then
                candidate = {
                    url = resolved,
                    ext = "epub",
                    headers = {},
                }
            end
        end
    end
    pageRes = nil
    collectgarbage("step", 16)
    return candidate
end

local function ensureDir(dir)
    if not dir or dir == "" then
        return false, "Download directory is empty"
    end
    local cleanDir = dir
    if #cleanDir > 1 then
        cleanDir = cleanDir:gsub("/+$", "")
    end
    if cleanDir == "" then
        cleanDir = "/"
    end

    local okLfs, lfs = pcall(require, "lfs")
    if okLfs and lfs then
        if lfs.attributes(cleanDir, "mode") == "directory" then
            return true
        end
        local current = cleanDir:sub(1, 1) == "/" and "/" or ""
        for seg in cleanDir:gmatch("[^/]+") do
            if current == "" or current == "/" then
                current = current .. seg
            else
                current = current .. "/" .. seg
            end
            if lfs.attributes(current, "mode") ~= "directory" then
                lfs.mkdir(current)
            end
        end
        if lfs.attributes(cleanDir, "mode") == "directory" then
            return true
        end
        return false, "Could not create download directory: " .. dir
    end

    -- Fallback only when LuaFileSystem (lfs) is unavailable (e.g., standalone CLI tests)
    local safe = cleanDir:gsub("'", "'\\''")
    local res = os.execute("mkdir -p '" .. safe .. "'")
    if res == 0 or res == true then
        return true
    end
    return false, "Could not create download directory: " .. dir
end

M.ensureDir = ensureDir

local function looksLikeHtmlFile(path)
    local f = io.open(path, "rb")
    if not f then return false end
    local head = f:read(256) or ""
    f:close()
    local lower = head:lower():gsub("^%s+", "")
    return lower:sub(1, 9) == "<!doctype" or lower:sub(1, 5) == "<html"
end

function M.downloadItem(item, download_dir, catalogs, http_client)
    local client = http_client or http_mod.newClient()
    local candidates, resErr = M.resolveDownloadCandidates(item, catalogs, client)
    if not candidates or #candidates == 0 then
        return false, resErr or "No download candidates found"
    end

    local dirOk, dirErr = ensureDir(download_dir)
    if not dirOk then
        return false, dirErr
    end

    local cleanDir = download_dir:gsub("/+$", "")
    local lastErr = "All download candidates failed"

    local function finalize(partPath, targetPath)
        os.remove(targetPath)
        local rnOk, rnErr = os.rename(partPath, targetPath)
        if rnOk then
            return true, targetPath
        end
        os.remove(partPath)
        lastErr = "Failed to finalize file: " .. tostring(rnErr)
        return false, nil
    end

    -- Direct links: unknown format until the bytes arrive, so sniff it.
    local function trySniffCandidate(cand)
        local partPath = cleanDir .. "/." .. cand.file_id .. ".part"
        local ok, resp, dlErr = client.downloadToFile(cand.url, partPath, cand.headers, { timeout = cand.timeout })
        if not ok then
            os.remove(partPath)
            lastErr = tostring(dlErr or "download failed")
            if lastErr == "HTTP 401" or lastErr == "HTTP 403" then
                lastErr = "Link needs a login or blocked this device (" .. lastErr .. "). Use a public direct download link."
            end
            return false, nil
        end
        local headers = (resp and resp.headers) or {}
        local hint = M.linkExtHint(cand.url, headers["content-disposition"])
        local ext, why = M.detectBookFormat(partPath, hint, headers["content-type"])
        if not ext then
            os.remove(partPath)
            lastErr = why
            return false, nil
        end
        local filename = M.sanitizeFilename(item.author, item.title, cand.file_id, ext)
        return finalize(partPath, cleanDir .. "/" .. filename)
    end

    local function tryCandidate(cand)
        if cand.sniff then
            return trySniffCandidate(cand)
        end
        local filename = M.sanitizeFilename(item.author, item.title, cand.file_id or item.book_id, cand.ext)
        local targetPath = cleanDir .. "/" .. filename
        local partPath = targetPath .. ".part"

        local ok, resp, dlErr = client.downloadToFile(cand.url, partPath, cand.headers, { timeout = cand.timeout })
        if ok then
            local contentType = (resp and resp.headers and resp.headers["content-type"] or ""):lower()
            if contentType:find("text/html", 1, true) or looksLikeHtmlFile(partPath) then
                os.remove(partPath)
                lastErr = "Server returned HTML page instead of a book file"
            else
                os.remove(targetPath)
                local rnOk, rnErr = os.rename(partPath, targetPath)
                if rnOk then
                    return true, targetPath
                end
                os.remove(partPath)
                lastErr = "Failed to finalize file: " .. tostring(rnErr)
            end
        else
            os.remove(partPath)
            lastErr = tostring(dlErr or "download failed")
            if lastErr == "HTTP 403" and item.source == "oapen" then
                lastErr = "OAPEN refused access from this network (HTTP 403)"
            elseif lastErr == "HTTP 403" and item.source == "wikisource" then
                lastErr = "Wikisource export service refused access from this network (HTTP 403)"
            end
        end
        return false, nil
    end

    for _, cand in ipairs(candidates) do
        local ok, savedPath = tryCandidate(cand)
        if ok then
            return true, savedPath
        end
    end

    -- Lazy fallback for Standard Ebooks: only scrape the HTML page if direct EPUB URLs fail
    if item.source == "standard_ebooks" then
        local fallbackCand = resolveStandardEbooksHtmlFallback(item.book_id, client)
        if fallbackCand then
            local ok, savedPath = tryCandidate(fallbackCand)
            if ok then
                return true, savedPath
            end
        end
    end

    return false, lastErr
end

function M.syncPendingQueue(cfg, download_dir, api_client, http_client, progress_cb)
    local items, listErr = api_client.listQueue(cfg, "pending", http_client)
    if not items then
        return nil, listErr or "Failed to fetch pending queue"
    end

    local total = #items
    local needsCatalogs = false
    for idx = 1, total do
        if items[idx] and items[idx].source == "opds" then
            needsCatalogs = true
            break
        end
    end

    local catalogs = {}
    if needsCatalogs then
        local fetchedCats = api_client.listCatalogs(cfg, http_client)
        if type(fetchedCats) == "table" then
            catalogs = fetchedCats
        end
    end

    local summary = {
        total = total,
        downloaded = 0,
        failed = 0,
        results = {},
    }

    for idx = 1, total do
        local item = items[idx]
        if progress_cb then
            progress_cb(idx, total, item)
        end
        pcall(api_client.updateItem, cfg, item.queue_id, { status = "downloading" }, http_client)

        local ok, pathOrErr = M.downloadItem(item, download_dir, catalogs, http_client)
        if ok then
            summary.downloaded = summary.downloaded + 1
            summary.results[#summary.results + 1] = {
                queue_id = item.queue_id,
                title = item.title,
                status = "downloaded",
                saved_path = pathOrErr,
            }
            pcall(api_client.updateItem, cfg, item.queue_id, {
                status = "downloaded",
                saved_path = pathOrErr,
                error_message = "",
            }, http_client)
        else
            local errMsg = tostring(pathOrErr):sub(1, 200)
            summary.failed = summary.failed + 1
            summary.results[#summary.results + 1] = {
                queue_id = item.queue_id,
                title = item.title,
                status = "failed",
                error_message = errMsg,
            }
            pcall(api_client.updateItem, cfg, item.queue_id, {
                status = "failed",
                error_message = errMsg,
            }, http_client)
        end
        items[idx] = nil
        collectgarbage("collect")
    end

    catalogs = nil
    items = nil
    collectgarbage("collect")
    return summary, nil
end

return M
