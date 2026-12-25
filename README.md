# Kompanion

**Out-of-the-box, ID-only book queueing from Android to Kindle (KOReader) with 6-digit linking.**

Your phone **never** downloads e-book binaries. It only browses legal public-domain and self-hosted catalogs, sends the **book ID + metadata** to **Kompanion Cloud** (hosted on Google Cloud Run + Firestore), and your Kindle (via `kompanion.koplugin`) pulls the queue and **downloads the book file directly from the source onto the Kindle**.

## Live Cloud Portal (Zero Self-Hosting)

- **Cloud URL**: https://kompanion-relay-aqc3hxahnq-as.a.run.app
- **Downloads (APK & Plugin)**: [GitHub Releases](https://github.com/vyasvihaanv-cyber/kompanion/releases)
- Pre-configured inside both the Android APK (`v1.2.0`) and `kompanion.koplugin`.
- Reverse-proxies Firebase Auth handlers (`/__/auth/*`) on Kompanion's own Cloud Run host (no `firebaseapp.com` redirect domain) and ships a PWA `manifest.json` + icon.

## Install on Kindle via Storefront (Recommended)

`vyasvihaanv-cyber/kompanion` is packaged for **KOReader Storefront** (tagged `koreader-plugin`, root `kompanion.koplugin/_meta.lua` with literal `version`, and `kompanion.koplugin.zip` attached on every GitHub Release):

1. Open KOReader → **Tools → Storefront**.
2. Add or search repository: **`vyasvihaanv-cyber/kompanion`**
3. Tap **Install** and restart KOReader.

*(Manual alternative: download `kompanion.koplugin.zip` from [GitHub Releases](https://github.com/vyasvihaanv-cyber/kompanion/releases) and extract into `/mnt/us/koreader/plugins/`.)*

## Quick 6-Digit Setup

1. **Link your phone**:
   - Download `kompanion-v1.2.0.apk` from [GitHub Releases](https://github.com/vyasvihaanv-cyber/kompanion/releases) and install on Android.
   - Open **Kompanion** → **Settings** → tap **1. Sign in with Google on Kompanion**.
   - Click **Get 6-Digit Link Code** in the browser.
   - Enter those 6 digits in the Android app and tap **2. Link Phone**.
2. **Link your Kindle**:
   - In the **Kompanion** Android app → **Settings** → tap **Generate 6-Digit Code for Kindle** *(or generate one from the web portal)*.
   - On your Kindle in KOReader: **Tools → Kompanion → Link Kindle (6-digit code)** and enter the 6 digits.
   - Each device gets its own hashed Sync Key (`kmp_...`), so linking your Kindle never logs out your phone.

## Architecture

```mermaid
flowchart LR
    Phone["Android Companion App\n(companion-app/)"] -- "POST /api/v1/queue\n(book_id + metadata only)" --> Relay["Kompanion Cloud Relay\n(Cloud Run + Firestore)"]
    Web["Web Portal / PWA\n(Google Sign-In)"] -- "6-Digit Code + Live Queue" --> Relay
    Relay -- "GET /api/v1/queue?status=pending\nPATCH status/saved_path" --> Kindle["Kindle + KOReader\n(kompanion.koplugin/)"]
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
- Node.js 22 HTTP server on **Google Cloud Run** (`asia-southeast1`) backed by **Firestore Enterprise** (`kompanion-db`) and **Firebase Auth (Google Sign-In)**.
- Issues short-lived, single-use **6-digit link codes** (`pair_codes` SHA-256 hashed, transactional claim, rate-limited per IP) that exchange for per-device hashed Sync Keys (`sync_keys`).
- Local unit tests: `cd relay-server && npm test`.

### 2. KOReader Plugin (`kompanion.koplugin/`)
- Lua 5.1 / LuaJIT compatible plugin pre-pointed at the live Cloud Run URL with built-in **Link Kindle (6-digit code)** and Storefront-compatible root `_meta.lua`.
- Run tests: `luajit kompanion.koplugin/tests/test_kompanion.lua`.

### 3. Android Companion App (`companion-app/`)
- Standalone Kotlin + Jetpack Compose app (`com.kompanion.app`, `v1.2.0`) pre-pointed at the live Cloud Run URL with built-in 6-digit phone linking & Kindle code generation.
- R8-minified, resource-shrunk release APK (~1.5 MB):
  `cd companion-app && ./gradlew testDebugUnitTest assembleRelease`
