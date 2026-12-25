-- Standalone LuaJIT / Lua 5.1 unit test suite for Kompanion KOReader plugin.

local scriptPath = debug.getinfo(1, "S").source:match("^@(.*)$")
local testDir = scriptPath:match("^(.*)/[^/]+$") or "."
local pluginDir = testDir .. "/.."
package.path = pluginDir .. "/?.lua;" .. package.path

local http_mod = require("kompanion_http")
local api = require("kompanion_api")
local resolver = require("kompanion_resolver")

local passed = 0
local failed = 0

local function test(name, fn)
    local ok, err = pcall(fn)
    if ok then
        passed = passed + 1
        print("PASS: " .. name)
    else
        failed = failed + 1
        print("FAIL: " .. name .. " -> " .. tostring(err))
    end
end

local function assertEqual(actual, expected, msg)
    if actual ~= expected then
        error((msg or "assertEqual") .. ": expected " .. tostring(expected) .. ", got " .. tostring(actual))
    end
end

local function assertTrue(val, msg)
    if not val then
        error(msg or "expected truthy value")
    end
end

local function assertFalse(val, msg)
    if val then
        error(msg or "expected falsy value")
    end
end

local function readFile(path)
    local f = assert(io.open(path, "rb"))
    local data = f:read("*a")
    f:close()
    return data
end

local function makeTempDir()
    local p = assert(io.popen("mktemp -d /tmp/kompanion-lua-test-XXXXXX"))
    local dir = p:read("*l")
    p:close()
    return dir
end

-- Syntax check all plugin files including KOReader UI files
test("all plugin Lua files compile cleanly under LuaJIT/Lua 5.1", function()
    for _, fname in ipairs({ "_meta.lua", "kompanion_http.lua", "kompanion_api.lua", "kompanion_resolver.lua", "main.lua" }) do
        local chunk, err = loadfile(pluginDir .. "/" .. fname)
        assertTrue(chunk ~= nil, fname .. " failed to parse: " .. tostring(err))
    end
end)

test("validateBookId enforces strict rules per source and blocks traversal", function()
    assertTrue(resolver.validateBookId("gutenberg", "1342"))
    assertFalse(resolver.validateBookId("gutenberg", "abc"))
    assertTrue(resolver.validateBookId("standard_ebooks", "jane-austen/pride-and-prejudice"))
    assertFalse(resolver.validateBookId("standard_ebooks", "single"))
    assertFalse(resolver.validateBookId("standard_ebooks", "author/../secret"))
    assertTrue(resolver.validateBookId("internet_archive", "mobydickorwhale01melv"))
    assertFalse(resolver.validateBookId("internet_archive", "../etc/passwd"))
    assertTrue(resolver.validateBookId("opds", "urn:uuid:abc-123"))
    assertFalse(resolver.validateBookId("opds", "foo/../bar"))
    assertFalse(resolver.validateBookId("other", "123"))
end)

test("sanitizeFilename strips illegal chars and formats author - title [id].ext", function()
    local fn = resolver.sanitizeFilename("Jane Austen", 'Pride: "Prejudice"?', "1342", "epub")
    assertEqual(fn, "Jane Austen - Pride Prejudice [1342].epub")
    local fn2 = resolver.sanitizeFilename("", "A/B\\C*D", "ia_01", "PDF")
    assertEqual(fn2, "A B C D [ia_01].pdf")
end)

test("base64Encode and JSON round-trip work accurately", function()
    assertEqual(http_mod.base64Encode("reader:secret"), "cmVhZGVyOnNlY3JldA==")
    local encoded = http_mod.jsonEncode({ status = "downloaded", count = 2, ok = true, items = { "a", "b" } })
    local decoded = http_mod.jsonDecode(encoded)
    assertEqual(decoded.status, "downloaded")
    assertEqual(decoded.count, 2)
    assertEqual(decoded.ok, true)
    assertEqual(decoded.items[1], "a")
    assertEqual(decoded.items[2], "b")
end)

test("gutenberg resolution builds ordered candidates and falls back on 404", function()
    local tmpDir = makeTempDir()
    local seen = {}
    local fakeClient = http_mod.newClient({
        request_fn = function(req)
            seen[#seen + 1] = req.url
            if req.url:find("epub3.images", 1, true) then
                return { status = 404, headers = {}, body = "Not found" }
            end
            return { status = 200, headers = { ["content-type"] = "application/epub+zip" }, body = "PK\003\004FAKEEPUB" }
        end,
    })
    local ok, savedPath = resolver.downloadItem({
        source = "gutenberg",
        book_id = "1342",
        title = "Pride and Prejudice",
        author = "Jane Austen",
        format = "epub",
    }, tmpDir, {}, fakeClient)
    assertTrue(ok, "expected download success: " .. tostring(savedPath))
    assertEqual(#seen, 2)
    assertTrue(seen[1]:find("1342%.epub3%.images") ~= nil)
    assertTrue(seen[2]:find("1342%.epub%.noimages") ~= nil)
    assertEqual(readFile(savedPath), "PK\003\004FAKEEPUB")
    os.execute("rm -rf '" .. tmpDir .. "'")
end)

test("standard_ebooks resolves slug to canonical EPUB URL", function()
    local cands, err = resolver.resolveDownloadCandidates({
        source = "standard_ebooks",
        book_id = "jane-austen/pride-and-prejudice",
        title = "Pride and Prejudice",
        format = "epub",
    }, {}, nil)
    assertTrue(cands ~= nil, err)
    assertEqual(
        cands[1].url,
        "https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice/downloads/jane-austen_pride-and-prejudice.epub?source=download"
    )
end)

test("internet_archive parses metadata JSON and selects best non-encrypted EPUB", function()
    local fakeClient = http_mod.newClient({
        request_fn = function(req)
            assertEqual(req.url, "https://archive.org/metadata/demo_book_01/files")
            return {
                status = 200,
                headers = { ["content-type"] = "application/json" },
                body = http_mod.jsonEncode({
                    result = {
                        { name = "demo_encrypted.epub", format = "EPUB" },
                        { name = "demo book.epub", format = "EPUB" },
                        { name = "demo.pdf", format = "Text PDF" },
                    },
                }),
            }
        end,
    })
    local cands, err = resolver.resolveDownloadCandidates({
        source = "internet_archive",
        book_id = "demo_book_01",
        title = "Demo Book",
        format = "epub",
    }, {}, fakeClient)
    assertTrue(cands ~= nil, err)
    assertEqual(cands[1].url, "https://archive.org/download/demo_book_01/demo%20book.epub")
end)

test("opds resolves relative acquisition path with Basic Auth and rejects cross-origin", function()
    local catalogs = {
        {
            id = "home-calibre",
            name = "Home Calibre",
            base_url = "http://192.168.1.50:8080/opds",
            username = "reader",
            password = "secret",
        },
    }
    local cands, err = resolver.resolveDownloadCandidates({
        source = "opds",
        catalog_id = "home-calibre",
        book_id = "urn:uuid:123",
        acquisition_path = "/get/epub/42/Calibre",
        format = "epub",
    }, catalogs, nil)
    assertTrue(cands ~= nil, err)
    assertEqual(cands[1].url, "http://192.168.1.50:8080/get/epub/42/Calibre")
    assertEqual(cands[1].headers["Authorization"], "Basic cmVhZGVyOnNlY3JldA==")

    -- Cross-origin must be refused
    local badCands, badErr = resolver.resolveDownloadCandidates({
        source = "opds",
        catalog_id = "home-calibre",
        book_id = "urn:uuid:999",
        acquisition_path = "https://evil.example.org/malware.epub",
        format = "epub",
    }, catalogs, nil)
    assertTrue(badCands == nil)
    assertTrue(tostring(badErr):find("outside configured catalog origin") ~= nil)
end)

test("opds falls back to feed lookup when acquisition_path is omitted", function()
    local catalogs = {
        { id = "calibre", name = "Calibre", base_url = "http://10.0.0.5:8080/opds" },
    }
    local feedXml = [[
        <feed>
          <entry>
            <id>urn:uuid:book-42</id>
            <title>My Self-Hosted Book</title>
            <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/get/epub/42" />
          </entry>
        </feed>
    ]]
    local fakeClient = http_mod.newClient({
        request_fn = function()
            return { status = 200, headers = { ["content-type"] = "application/atom+xml" }, body = feedXml }
        end,
    })
    local cands, err = resolver.resolveDownloadCandidates({
        source = "opds",
        catalog_id = "calibre",
        book_id = "urn:uuid:book-42",
        title = "My Self-Hosted Book",
        format = "epub",
    }, catalogs, fakeClient)
    assertTrue(cands ~= nil, err)
    assertEqual(cands[1].url, "http://10.0.0.5:8080/get/epub/42")
end)

test("syncPendingQueue downloads items, rejects HTML error pages, and reports status patches", function()
    local tmpDir = makeTempDir()
    local patches = {}
    local mockApi = {
        listCatalogs = function() return {} end,
        listQueue = function()
            return {
                { queue_id = "q-1", source = "gutenberg", book_id = "84", title = "Frankenstein", author = "Mary Shelley", format = "epub" },
                { queue_id = "q-2", source = "gutenberg", book_id = "999999", title = "Missing", author = "Nobody", format = "epub" },
            }
        end,
        updateItem = function(_, qid, patch)
            patches[#patches + 1] = { queue_id = qid, status = patch.status, saved_path = patch.saved_path }
        end,
    }
    local fakeClient = http_mod.newClient({
        request_fn = function(req)
            if req.url:find("/84", 1, true) then
                return { status = 200, headers = { ["content-type"] = "application/epub+zip" }, body = "PK\003\004EPUB" }
            end
            return { status = 200, headers = { ["content-type"] = "text/html" }, body = "<html>Not found</html>" }
        end,
    })

    local summary, err = resolver.syncPendingQueue({ relay_url = "http://localhost:8787" }, tmpDir, mockApi, fakeClient)
    assertTrue(summary ~= nil, err)
    assertEqual(summary.total, 2)
    assertEqual(summary.downloaded, 1)
    assertEqual(summary.failed, 1)
    assertEqual(patches[1].queue_id, "q-1")
    assertEqual(patches[1].status, "downloading")
    assertEqual(patches[2].queue_id, "q-1")
    assertEqual(patches[2].status, "downloaded")
    assertEqual(patches[3].queue_id, "q-2")
    assertEqual(patches[3].status, "downloading")
    assertEqual(patches[4].queue_id, "q-2")
    assertEqual(patches[4].status, "failed")
    os.execute("rm -rf '" .. tmpDir .. "'")
end)

test("claimPairCode validates 6 digits, strips spaces, and handles relay errors", function()
    local seenBody = nil
    local okClient = http_mod.newClient({
        request_fn = function(req)
            assertEqual(req.method, "POST")
            assertTrue(req.url:find("/api/v1/pair/claim", 1, true) ~= nil)
            seenBody = http_mod.jsonDecode(req.body or "{}")
            return {
                status = 200,
                headers = { ["content-type"] = "application/json" },
                body = http_mod.jsonEncode({ sync_key = "kmp_linked123456", device_id = "kindle-1" }),
            }
        end,
    })
    local res, err = api.claimPairCode({ relay_url = "https://relay.example.com" }, "482 917", "kindle", okClient)
    assertTrue(res ~= nil, err)
    assertEqual(seenBody.code, "482917")
    assertEqual(seenBody.device_label, "kindle")
    assertEqual(res.sync_key, "kmp_linked123456")
    assertEqual(res.device_id, "kindle-1")

    local badRes, badErr = api.claimPairCode({ relay_url = "https://relay.example.com" }, "12ab", "kindle", okClient)
    assertTrue(badRes == nil)
    assertTrue(tostring(badErr):find("6%-digit") ~= nil)

    local errClient = http_mod.newClient({
        request_fn = function()
            return {
                status = 400,
                headers = { ["content-type"] = "application/json" },
                body = http_mod.jsonEncode({ error = "Invalid, expired, or already-used pairing code." }),
            }
        end,
    })
    local expRes, expErr = api.claimPairCode({ relay_url = "https://relay.example.com" }, "111222", "kindle", errClient)
    assertTrue(expRes == nil)
    assertTrue(tostring(expErr):find("expired") ~= nil)
end)

print(string.format("\nKompanion Lua tests: %d passed, %d failed", passed, failed))
if failed > 0 then
    os.exit(1)
end
