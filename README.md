# Kompanion

**ID-only book queueing from Android to Kindle (KOReader).**

Your phone **never** downloads e-book binaries. It only browses legal public-domain and self-hosted catalogs, sends the **book ID + metadata** to your self-hosted relay server, and your Kindle (via the `kompanion.koplugin` KOReader plugin) pulls the queue and **downloads the book file directly from the source onto the Kindle**.

## Architecture

```mermaid
flowchart LR
    Phone["Android Companion App\n(companion-app/)"] -- "POST /api/v1/queue\n(book_id + metadata only)" --> Relay["Self-Hosted Relay Server\n(relay-server/)"]
    Relay -- "GET /api/v1/queue?status=pending\nPATCH status/saved_path" --> Kindle["Kindle + KOReader\n(koplugin/kompanion.koplugin/)"]
    Kindle -- "Direct EPUB/PDF download\nresolved from book_id" --> Sources["Gutenberg / Standard Ebooks /\nInternet Archive / Your OPDS Server"]
```

## Supported Sources

| Source key | Catalog | Phone searches via | Kindle downloads directly from |
|---|---|---|---|
| `gutenberg` | Project Gutenberg | `gutendex.com/books` | `gutenberg.org` (numeric ID) |
| `standard_ebooks` | Standard Ebooks | `standardebooks.org/feeds/opds/all` | `standardebooks.org` (slug ID, e.g. `jane-austen/pride-and-prejudice`) |
| `internet_archive` | Open Library / Internet Archive (`ebook_access == "public"` only) | `openlibrary.org/search.json` | `archive.org/metadata/<id>/files` → `archive.org/download/<id>/<file>` |
| `opds` | Self-hosted OPDS 1.2 (Calibre, Kavita, Komga) | Your configured OPDS feed | Same-origin acquisition path on your OPDS server |

---

## 1. Self-Hosted Relay Server (`relay-server/`)

Zero-dependency Node.js (>= 18) HTTP server with Bearer token auth, atomic JSON persistence, ID-only validation, and deduplication.

### Run with Node.js

```bash
cd relay-server
API_TOKEN="your-strong-secret-token" PORT=8787 DATA_FILE=./data/store.json npm start
```

### Run with Docker Compose

```bash
cd relay-server
KOMPANION_API_TOKEN="your-strong-secret-token" docker compose up -d --build
```

### Endpoints

- `GET /health` — unauthenticated health check (`{ ok: true, service: "kompanion-relay", version: "1.0.0" }`).
- All `/api/v1/*` routes require `Authorization: Bearer <API_TOKEN>`:
  - `GET /api/v1/queue?device_id=default&status=pending`
  - `POST /api/v1/queue` — rejects binary/content upload fields (`file`, `content`, `data`, `base64`, etc.).
  - `PATCH /api/v1/queue/:queue_id` — update `status` (`pending` / `downloading` / `downloaded` / `failed`), `saved_path`, `error_message`.
  - `DELETE /api/v1/queue/:queue_id` — delete one queued entry.
  - `DELETE /api/v1/queue?device_id=default&status=downloaded` — bulk clear matching entries.
  - `GET /api/v1/catalogs?device_id=default` — fetch OPDS catalog configs for Kindle resolution.
  - `PUT /api/v1/catalogs?device_id=default` — sync OPDS catalog configs from the Android app.

### Tests

```bash
cd relay-server
npm test
```

---

## 2. KOReader Plugin (`koplugin/kompanion.koplugin/`)

Lua 5.1 / LuaJIT compatible plugin for KOReader.

### Install on Kindle

1. Copy the entire `koplugin/kompanion.koplugin/` folder to your Kindle at:
   `/mnt/us/koreader/plugins/kompanion.koplugin/`
2. Restart KOReader.
3. Open **Tools → Kompanion → Settings** and configure:
   - **Relay URL** (e.g. `http://192.168.1.20:8787` or your HTTPS tunnel/domain)
   - **API Token** (must match `API_TOKEN` on the relay)
   - **Device ID** (must match the Android app, default `default`)
   - **Download folder** (defaults to `/mnt/us/documents/Kompanion` on Kindle)
   - **Auto-sync on Wi-Fi** (optional toggle)

Or copy the generated `kompanion.lua` snippet from the Android app's **Settings** tab to `/mnt/us/koreader/settings/kompanion.lua`.

### Usage in KOReader

- **Sync & download queued books**: pulls all `pending` items, resolves each book ID directly to its legal/self-hosted EPUB/PDF URL, downloads to `<file>.part`, verifies it isn't an HTML error page, atomically renames it, refreshes FileManager, and reports status back to the relay.
- **View queue**: browse all items with status badges. Tap a `pending`/`failed` item to download immediately, or tap a `downloaded` item to open it in the reader.

### Tests

```bash
luajit koplugin/kompanion.koplugin/tests/test_kompanion.lua
```

---

## 3. Standalone Android Companion App (`companion-app/`)

Standalone Kotlin + Jetpack Compose app (`com.kompanion.app`) with four tabs:

- **Browse**: search Project Gutenberg, Standard Ebooks, Open Library (public-domain only), and your configured OPDS catalogs. Includes **Add ID** to queue a book ID directly without searching.
- **Queue**: filter by status (`All`, `Pending`, `Downloading`, `Downloaded`, `Failed`), view Kindle `saved_path` or error details, re-queue, delete, or clear downloaded items.
- **Catalogs**: add/edit/delete custom OPDS 1.2 servers (Calibre Content Server, Kavita, Komga) with optional Basic Auth, then tap **Sync to Relay** so KOReader can resolve OPDS IDs directly.
- **Settings**: configure Relay URL, API Token, and Device ID, run **Test Connection**, and copy the generated `kompanion.lua` snippet for KOReader.

### Build & Test

```bash
cd companion-app
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is generated at `companion-app/app/build/outputs/apk/debug/app-debug.apk`.
