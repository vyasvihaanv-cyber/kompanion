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

test("http client rejects buffered responses exceeding max_bytes memory limit", function()
    local bigClient = http_mod.newClient({
        request_fn = function()
            return {
                status = 200,
                headers = { ["content-type"] = "application/json" },
                body = string.rep("x", 1024),
            }
        end,
    })
    local res, err = bigClient.request({
        url = "https://example.org/huge.json",
        method = "GET",
        max_bytes = 512,
    })
    assertTrue(res == nil)
    assertTrue(tostring(err):find("memory limit", 1, true) ~= nil, "unexpected error: " .. tostring(err))
end)

test("optimized fallback JSON parser handles escapes, unicode, empty strings, and 50KB payload", function()
    local longText = string.rep("Hello world! ", 4000) -- ~52 KB
    local raw = '{"empty":"","escaped":"line1\\nline2\\t\\"quoted\\"\\\\slash","unicode":"caf\\u00e9","large":"' .. longText .. '"}'
    local decoded = http_mod.jsonDecode(raw)
    assertEqual(decoded.empty, "")
    assertEqual(decoded.escaped, 'line1\nline2\t"quoted"\\slash')
    assertEqual(decoded.unicode, "caf\195\169")
    assertEqual(#decoded.large, #longText)
end)

test("ensureDir creates nested directories recursively and avoids os.execute when lfs is present", function()
    local tmpDir = makeTempDir()
    local nested = tmpDir .. "/nested/a/b"
    local ok, err = resolver.ensureDir(nested)
    assertTrue(ok, "ensureDir failed: " .. tostring(err))
    local check = assert(io.popen("test -d '" .. nested .. "' && echo OK"))
    assertEqual(check:read("*l"), "OK")
    check:close()
    os.execute("rm -rf '" .. tmpDir .. "'")

    -- Test pure-Lua recursive lfs branch without invoking os.execute
    local savedLfs = package.loaded["lfs"]
    local savedExec = os.execute
    local created = {}
    local dirs = { ["/mnt"] = true, ["/mnt/us"] = true }
    local execCalled = false

    package.loaded["lfs"] = {
        attributes = function(p, mode)
            if dirs[p] then
                if mode == "mode" then return "directory" end
                return { mode = "directory" }
            end
            return nil
        end,
        mkdir = function(p)
            dirs[p] = true
            created[#created + 1] = p
            return true
        end,
    }
    os.execute = function(...)
        execCalled = true
        return savedExec(...)
    end

    local lfsOk, lfsErr = resolver.ensureDir("/mnt/us/documents/Kompanion/")
    package.loaded["lfs"] = savedLfs
    os.execute = savedExec

    assertTrue(lfsOk, "mocked lfs ensureDir failed: " .. tostring(lfsErr))
    assertFalse(execCalled, "ensureDir should not call os.execute when lfs is available")
    assertEqual(created[1], "/mnt/us/documents")
    assertEqual(created[2], "/mnt/us/documents/Kompanion")
end)

test("standard_ebooks HTML fallback is lazy (only fetched when direct EPUB URLs fail)", function()
    local tmpDir = makeTempDir()
    local seenDirect = {}
    local directOkClient = http_mod.newClient({
        request_fn = function(req)
            seenDirect[#seenDirect + 1] = req.url
            return { status = 200, headers = { ["content-type"] = "application/epub+zip" }, body = "PK\003\004SEEPUB" }
        end,
    })
    local ok1, saved1 = resolver.downloadItem({
        source = "standard_ebooks",
        book_id = "jane-austen/pride-and-prejudice",
        title = "Pride and Prejudice",
        author = "Jane Austen",
        format = "epub",
    }, tmpDir, {}, directOkClient)
    assertTrue(ok1, "direct SE download failed: " .. tostring(saved1))
    assertEqual(#seenDirect, 1, "HTML page must NOT be fetched when direct EPUB succeeds")

    local seenFallback = {}
    local fallbackClient = http_mod.newClient({
        request_fn = function(req)
            seenFallback[#seenFallback + 1] = req.url
            if req.url:find("/downloads/jane-austen_pride-and-prejudice.epub", 1, true) then
                return { status = 404, headers = {}, body = "Not found" }
            end
            if req.url == "https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice" then
                return {
                    status = 200,
                    headers = { ["content-type"] = "text/html" },
                    body = '<a href="/ebooks/jane-austen/pride-and-prejudice/downloads/alt_edition.epub?source=download">EPUB</a>',
                }
            end
            if req.url:find("alt_edition%.epub") then
                return { status = 200, headers = { ["content-type"] = "application/epub+zip" }, body = "PK\003\004ALTSE" }
            end
            return { status = 404, headers = {}, body = "Not found" }
        end,
    })
    local ok2, saved2 = resolver.downloadItem({
        source = "standard_ebooks",
        book_id = "jane-austen/pride-and-prejudice",
        title = "Pride and Prejudice",
        author = "Jane Austen",
        format = "epub",
    }, tmpDir, {}, fallbackClient)
    assertTrue(ok2, "fallback SE download failed: " .. tostring(saved2))
    assertEqual(#seenFallback, 4)
    assertEqual(seenFallback[3], "https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice")
    assertEqual(readFile(saved2), "PK\003\004ALTSE")
    os.execute("rm -rf '" .. tmpDir .. "'")
end)

test("mocked KOReader UI exercises Link Kindle (6-digit code), validation, safeCall, queue cap, and heap < 2MB", function()
    local stubNames = {
        "datastorage",
        "luasettings",
        "gettext",
        "ui/widget/container/widgetcontainer",
        "ui/uimanager",
        "ui/widget/inputdialog",
        "ui/widget/infomessage",
        "ui/widget/menu",
        "ui/network/manager",
        "ui/event",
        "apps/reader/readerui",
        "kompanion_http",
        "kompanion_api",
        "kompanion_resolver",
        "main",
    }
    local savedLoaded = {}
    for _, name in ipairs(stubNames) do
        savedLoaded[name] = package.loaded[name]
    end

    local function restoreLoaded()
        for _, name in ipairs(stubNames) do
            package.loaded[name] = savedLoaded[name]
        end
    end

    local runOk, runErr = pcall(function()
        local settingsStore = {}
        local shownWidgets = {}
        local closedWidgets = {}
        local lastInputDialog = nil
        local lastMenu = nil
        local pairClaimCalls = 0
        local lastClaimBody = nil
        local queueItems = {}
        for i = 1, 60 do
            queueItems[#queueItems + 1] = {
                queue_id = "q-" .. i,
                source = "gutenberg",
                book_id = tostring(1000 + i),
                title = "Book " .. i,
                author = "Author " .. i,
                status = "pending",
                format = "epub",
                extra_unused = string.rep("Z", 1024),
            }
        end

        package.loaded["datastorage"] = {
            getSettingsDir = function() return "/tmp" end,
            getFullDataDir = function() return "/tmp" end,
        }
        package.loaded["luasettings"] = {
            open = function()
                return {
                    readSetting = function(_, k) return settingsStore[k] end,
                    saveSetting = function(_, k, v) settingsStore[k] = v end,
                    flush = function() end,
                }
            end,
        }
        package.loaded["gettext"] = function(s) return s end
        package.loaded["ui/widget/container/widgetcontainer"] = {
            extend = function(base, o)
                o = o or {}
                setmetatable(o, { __index = base })
                return o
            end,
            new = function(cls, o)
                o = o or {}
                setmetatable(o, { __index = cls })
                return o
            end,
        }
        package.loaded["ui/uimanager"] = {
            show = function(_, w) shownWidgets[#shownWidgets + 1] = w end,
            close = function(_, w) closedWidgets[#closedWidgets + 1] = w end,
            forceRePaint = function() end,
            broadcastEvent = function() end,
        }
        package.loaded["ui/widget/inputdialog"] = {
            new = function(_, opts)
                local dlg = {
                    title = opts.title,
                    description = opts.description,
                    input_type = opts.input_type,
                    input_hint = opts.input_hint,
                    buttons = opts.buttons,
                    _text = opts.input or "",
                    getInputText = function(self) return self._text end,
                    onShowKeyboard = function(self) self._keyboard_shown = true end,
                }
                lastInputDialog = dlg
                return dlg
            end,
        }
        package.loaded["ui/widget/infomessage"] = {
            new = function(_, opts)
                return { kind = "InfoMessage", text = opts.text, timeout = opts.timeout }
            end,
        }
        package.loaded["ui/widget/menu"] = {
            new = function(_, opts)
                lastMenu = opts
                return opts
            end,
        }
        package.loaded["ui/network/manager"] = {
            runWhenOnline = function(_, fn) fn() end,
        }
        package.loaded["ui/event"] = {
            new = function(_, name) return { name = name } end,
        }
        package.loaded["apps/reader/readerui"] = {
            showReader = function() end,
        }

        local fakeHttpMod = {}
        for k, v in pairs(http_mod) do fakeHttpMod[k] = v end
        fakeHttpMod.newClient = function()
            return http_mod.newClient({
                request_fn = function(req)
                    if req.url:find("/api/v1/pair/claim", 1, true) then
                        pairClaimCalls = pairClaimCalls + 1
                        lastClaimBody = http_mod.jsonDecode(req.body or "{}")
                        return {
                            status = 200,
                            headers = { ["content-type"] = "application/json" },
                            body = http_mod.jsonEncode({ sync_key = "kmp_ui_test_999", device_id = "kindle-ui-1" }),
                        }
                    elseif req.url:find("/api/v1/queue", 1, true) then
                        return {
                            status = 200,
                            headers = { ["content-type"] = "application/json" },
                            body = http_mod.jsonEncode({ items = queueItems }),
                        }
                    end
                    return { status = 404, headers = {}, body = "not found" }
                end,
            })
        end
        package.loaded["kompanion_http"] = fakeHttpMod
        package.loaded["kompanion_api"] = nil
        package.loaded["kompanion_resolver"] = nil

        local Kompanion = dofile(pluginDir .. "/main.lua")
        local registered = false
        local plugin = Kompanion:new{
            ui = {
                menu = {
                    registerToMainMenu = function() registered = true end,
                },
            },
        }
        plugin:init()
        assertTrue(registered, "plugin must register to main menu")
        assertTrue(plugin.http_client == nil, "http_client must not be eagerly created at boot")

        local menuItems = {}
        plugin:addToMainMenu(menuItems)
        local sub = menuItems.kompanion.sub_item_table
        local linkEntry = nil
        local queueEntry = nil
        for _, entry in ipairs(sub) do
            if entry.text == "Link Kindle (6-digit code)" then linkEntry = entry end
            if entry.text == "View queue" then queueEntry = entry end
        end
        assertTrue(linkEntry ~= nil, "missing Link Kindle menu entry")
        assertTrue(queueEntry ~= nil, "missing View queue menu entry")

        -- 1. Invalid code must show error without network call
        linkEntry.callback()
        assertTrue(lastInputDialog ~= nil, "InputDialog should open")
        assertEqual(lastInputDialog.input_type, "number")
        assertTrue(lastInputDialog._keyboard_shown == true, "onShowKeyboard should be called")
        lastInputDialog._text = "12ab"
        lastInputDialog.buttons[1][2].callback()
        assertEqual(pairClaimCalls, 0, "invalid code must not hit relay")
        local invalidMsg = shownWidgets[#shownWidgets]
        assertTrue(invalidMsg and invalidMsg.text and invalidMsg.text:find("6%-digit") ~= nil)

        -- 2. Valid code with space should claim sync_key and save settings
        linkEntry.callback()
        lastInputDialog._text = "482 917"
        lastInputDialog.buttons[1][2].callback()
        assertEqual(pairClaimCalls, 1)
        assertEqual(lastClaimBody.code, "482917")
        assertEqual(settingsStore.api_token, "kmp_ui_test_999")
        assertEqual(settingsStore.device_id, "kindle-ui-1")
        local linkedMsg = shownWidgets[#shownWidgets]
        assertTrue(linkedMsg and linkedMsg.text and linkedMsg.text:find("Kindle linked!", 1, true) ~= nil)

        -- 3. safeCall catches thrown errors instead of crashing KOReader
        plugin:safeCall(function() error("boom test") end)
        local errMsg = shownWidgets[#shownWidgets]
        assertTrue(errMsg and errMsg.text and errMsg.text:find("boom test", 1, true) ~= nil)

        -- 4. Queue menu caps 60 items at 50 and clears entries on close_callback
        queueEntry.callback()
        assertTrue(lastMenu ~= nil, "Menu should open")
        assertEqual(#lastMenu.item_table, 50, "queue menu must cap rendered items at 50")
        assertTrue(lastMenu.title:find("50/60", 1, true) ~= nil)
        lastMenu.close_callback()
        assertEqual(#lastMenu.item_table, 0, "close_callback must clear menu entries")

        -- 5. LuaJIT heap memory check (< 2 MB, far below 15 MB Kindle RAM target)
        queueItems = nil
        shownWidgets = nil
        closedWidgets = nil
        lastInputDialog = nil
        lastMenu = nil
        collectgarbage("collect")
        collectgarbage("collect")
        local heapKb = collectgarbage("count")
        print(string.format("INFO: LuaJIT heap after UI + link + queue cycle: %.1f KB", heapKb))
        assertTrue(heapKb < 2048, string.format("LuaJIT heap too high: %.1f KB (limit 2048 KB)", heapKb))
    end)

    restoreLoaded()
    if not runOk then
        error(runErr)
    end
end)

print(string.format("\nKompanion Lua tests: %d passed, %d failed", passed, failed))
if failed > 0 then
    os.exit(1)
end
