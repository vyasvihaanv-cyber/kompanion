# Kompanion

**Out-of-the-box, ID-only book queueing from Android to Kindle (KOReader).**

Your phone **never** downloads e-book binaries. It only browses legal public-domain and self-hosted catalogs, sends the **book ID + metadata** to **Kompanion Cloud** (hosted on Google Cloud Run + Firestore), and your Kindle (via the `kompanion.koplugin` KOReader plugin) pulls the queue and **downloads the book file directly from the source onto the Kindle**.

## Live Cloud Portal (Zero Self-Hosting)

- **Cloud URL**: https://kompanion-relay-aqc3hxahnq-as.a.run.app
- Pre-configured inside both the Android APK (`v1.1.0`) and `kompanion.koplugin`.

### Quick Setup (30 Seconds)

1. Open **https://kompanion-relay-aqc3hxahnq-as.a.run.app** (or tap **Sign in with Google & Get Sync Key** in the Android app's **Settings** tab).
2. Click **Sign in with Google**, then click **Generate / Rotate Sync Key**.
3. Copy your `kmp_...` **Sync Key** into:
   - **Android App**: Settings → Sync Key → Save
   - **Kindle KOReader**: Tools → Kompanion → Settings → API Token (or copy the generated `kompanion.lua` snippet to `/mnt/us/koreader/settings/kompanion.lua`)

## Architecture

```mermaid
flowchart LR
    Phone["Android Companion App\n(companion-app/)"] -- "POST /api/v1/queue\n(book_id + metadata only)" --> Relay["Kompanion Cloud Relay\n(Cloud Run + Firestore)"]
    Web["Web Portal\n(Google Sign-In)"] -- "Sync Key + Live Queue" --> Relay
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

## Components

### 1. Cloud Relay & Web Portal (`relay-server/`)
- Node.js 22 HTTP server deployed on **Google Cloud Run** (`asia-southeast1`) backed by **Firestore Enterprise** (`kompanion-db`) and **Firebase Auth (Google Sign-In)**.
- Issues hashed per-user Device Sync Keys (`kmp_...`, SHA-256 stored in server-only `sync_keys`) so KOReader on Kindle needs zero OAuth popups.
- Local unit tests use an offline `RelayStore` (`cd relay-server && npm test`).

### 2. KOReader Plugin (`koplugin/kompanion.koplugin/`)
- Lua 5.1 / LuaJIT compatible plugin pre-pointed at the live Cloud Run URL.
- Unzip into `/mnt/us/koreader/plugins/kompanion.koplugin/` on your Kindle and restart KOReader.
- Run tests: `luajit koplugin/kompanion.koplugin/tests/test_kompanion.lua`.

### 3. Android Companion App (`companion-app/`)
- Standalone Kotlin + Jetpack Compose app (`com.kompanion.app`, `v1.1.0`) pre-pointed at the live Cloud Run URL.
- Tabs: **Browse**, **Queue**, **Catalogs**, **Settings**.
- R8-minified, resource-shrunk release APK (~1.5 MB):
  `cd companion-app && ./gradlew testDebugUnitTest assembleRelease`
