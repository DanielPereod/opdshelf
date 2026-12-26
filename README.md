<p align="center">
  <img src="static/logo.png" alt="OPDShelf Logo" width="200">
</p>
<h1 align="center">OPDShelf</h1>
<p align="center"><em>Host your own OPDS library server in seconds</em></p>
<p align="center">
  <a href="#features">Features</a> •
  <a href="#real-time-sync">Real-time sync</a> •
  <a href="#installation">Install</a> •
  <a href="#configuration">Configuration</a> •
  <a href="#releases-and-channels">Releases</a>
</p>

<p align="center">
  <img src="docs/screenshots/library.png" alt="OPDShelf library with the book details panel open" width="900">
</p>

<table>
  <tr>
    <td width="33%"><img src="docs/screenshots/grid-dark.png" alt="Cover grid in dark mode"></td>
    <td width="33%"><img src="docs/screenshots/edit.png" alt="Editing metadata with ISBN lookup"></td>
    <td width="33%"><img src="docs/screenshots/reader.png" alt="EPUB reader in the browser"></td>
  </tr>
  <tr>
    <td align="center"><sub>Cover grid, dark mode</sub></td>
    <td align="center"><sub>Metadata editor with ISBN lookup</sub></td>
    <td align="center"><sub>EPUB reader</sub></td>
  </tr>
</table>

---

## Features

- **Single Rust binary, no database.** Your folder structure is the library; new, changed and deleted files show up instantly.
- **OPDS 1.2 catalog** for any reader (KOReader, Moon+ Reader, Readest, Calibre…): recent books, titles, folders, authors and series, with search and pagination ([URLs](docs/opds.md)).
- **Web panel** in English and Spanish: list or cover grid, drag-and-drop uploads, metadata and cover editing (with ISBN lookup), authors and series shelves, folders you create and fill with one click or by dragging books onto them, bulk move, delete and **mark as read / unread**, light and dark themes, works on phones.
- **Read in the browser**: EPUB (text settings, two-page spread), PDF, comics (CBZ, CBR, CB7, CBT) and TXT.
- **Devices page**: every device that syncs, whether it is connected right now, the books it is on and how far, and a live feed of reading activity.
- **Android app** and **KOReader plugin**, downloadable from the panel.
- EPUB, PDF, FB2, MOBI, AZW, CBZ, CBR, DJVU, RTF, TXT and more. Metadata and covers are read from the files, which are never modified.
- Optional username and password (Basic auth for readers, a login form for the panel).
- **Articles**: paste a web address in the panel, or share a page to the Android app, and its text and pictures are saved as an EPUB, without menus or ads. Articles have their own shelf in the panel, the catalog and the app, apart from the books, and read and sync like any book (KOReader and Kindle included).
- Read-only API keys, so other apps can read your library catalog, reading statistics, highlights, positions and covers without your password ([docs/sync.md](docs/sync.md#api-keys)).

## Real-time sync

Your reading position follows you between the browser, the Android app and KOReader **in real time**. Each reader keeps a live connection to the server, so a page turned on the phone shows up on the Kobo or Kindle within seconds, and the other way round, without KOReader's Progress sync (kosync).

- Reading offline is fine: the position is kept and sent once back online, with the time it was read, so newer reading done elsewhere always wins.
- When another device is further ahead, the reader goes there and says from where; when it is behind, or both read separately, it asks.
- **Set as last position**: select a sentence on any device and the others open the book exactly there.
- **Highlights and notes** sync too, in colour, between the browser, the app and KOReader. Each book has a Highlights tab in the panel, by chapter, with search, filters, a jump into the reader and export to Markdown or JSON.
- Books are matched by content, so a position follows a renamed or moved file. Finished books show 100 % everywhere.

Details, conflict handling and the API: [docs/sync.md](docs/sync.md).

### KOReader plugin

Download it from the panel (or the [`koreader-latest`](https://github.com/DanielPereod/opdshelf/releases/tag/koreader-latest) release), unzip `opdshelf.koplugin` into KOReader's `plugins` folder and restart. Downloaded from the panel it comes set up with the server and your login; otherwise enter them in **Tools → OPDShelf → Server**. It updates itself from the server (it asks at start when there is a new version; after **Later** it waits three days), and **Tools → OPDShelf → Status and updates** shows its version, the connection, what is waiting to be sent and the last error. Besides live sync it brings:

- **Library**: the server's catalog with covers, search and downloads (in the background, so e-ink screens such as Kindle keep refreshing).
- **Home screen**: works as KOReader's launcher, with today's reading and streak, the book to continue, the books started on any device, the newest books on the server and KOReader's own screens one tap away.

### Android app

Download it from the panel (or the [`android-latest`](https://github.com/DanielPereod/opdshelf/releases/tag/android-latest) release). Browse and download the catalog, read offline with a [Readium](https://readium.org) reader (themes, bookmarks, search, volume keys), filter your books by reading state, and sync as above. To connect it, scan the QR code under **Settings → Apps and connections** in the panel. Building and signing: [docs/android.md](docs/android.md).

---

## Installation

### Docker Compose

The Docker image `koalilla/opds-server` runs on **linux/amd64** and **linux/arm64** (PC, NAS, Raspberry Pi).

```yaml
services:
  opdshelf:
    image: koalilla/opds-server:latest
    container_name: opdshelf
    ports:
      - "3000:3000"
    volumes:
      - ./books:/app/books
    environment:
      - ADMIN_USERNAME=admin
      - ADMIN_PASSWORD=change-me
    restart: unless-stopped
```

```bash
docker compose up -d
```

Open the panel at **http://localhost:3000/admin** and add **http://localhost:3000/** to your reader as an OPDS catalog.

The books folder must be writable (edits, covers and thumbnails are kept in `books/.opdshelf`). To mount it read-only, add `:ro` and point `DATA_DIR` to another volume. On network shares (SMB/NFS), add `WATCH=false`. On CasaOS, paste the Compose file above in **App Store → Custom Install**.

### Linux with systemd

Run OPDShelf without Docker as a user service that starts when you log in.

Download `SHA256SUMS` and the archive for your CPU from the **same** [stable release](https://github.com/DanielPereod/opdshelf/releases/latest). Choose `amd64` for `x86_64` or `arm64` for `aarch64`. The archive contains a single executable with the web panel embedded. Install `poppler-utils` and `libarchive-tools` for PDF covers and comic support.

Run these commands in the download directory, changing the archive name for ARM64.

```bash
archive=opdshelf-linux-amd64.tar.gz
grep -F "  $archive" SHA256SUMS | sha256sum --check - &&
  mkdir -p ~/.local/bin ~/Books ~/.config/systemd/user &&
  tar -xzf "$archive" -C ~/.local/bin opdshelf
```

Save the following as `~/.config/systemd/user/opdshelf.service`. Adjust `BOOKS_DIR` to your library. The service runs as your account and stores settings and progress separately from the books.

```ini
[Unit]
Description=OPDShelf library server

[Service]
ExecStart=%h/.local/bin/opdshelf
Environment=HOST=127.0.0.1
Environment=BOOKS_DIR=%h/Books
Environment=DATA_DIR=%h/.local/share/opdshelf
Restart=on-failure

[Install]
WantedBy=default.target
```

```bash
systemctl --user daemon-reload
systemctl --user enable --now opdshelf
```

Open [the panel](http://127.0.0.1:3000/admin). This configuration only accepts local connections. See the [systemd guide](docs/systemd.md) for network access, running after logout, logs and upgrades.

### Build from source

Install [Rust](https://rustup.rs) and [Node.js](https://nodejs.org) before building.

```bash
npm ci && npm run build
cargo build --release
BOOKS_DIR=~/Books ./target/release/opdshelf
```

Coming from 1.x? See [docs/upgrading.md](docs/upgrading.md).

---

## Configuration

All settings are environment variables.

| Variable | Default | Description |
|----------|---------|-------------|
| `PORT` | `3000` | Port to listen on |
| `HOST` | `0.0.0.0` | Address to bind to |
| `BOOKS_DIR` | `./books` | Library folder (scanned recursively) |
| `ADMIN_USERNAME` | none | Username. Authentication is enabled only when both username and password are set |
| `ADMIN_PASSWORD` | none | Password. Changing it logs out every session |
| `BASE_URL` | detected | Public URL used in feed links, e.g. `https://books.example.com`. Without it the URL is taken from the `Host` and `X-Forwarded-Proto`/`X-Forwarded-Host` headers |
| `ALLOWED_EXTENSIONS` | see below | Comma-separated list of extensions that are listed and accepted on upload |
| `EXCLUDE_EXTENSIONS` | none | Extensions removed from the allowed list, e.g. `zip,txt` |
| `PAGE_SIZE` | `50` | Books per page in OPDS feeds |
| `MAX_UPLOAD_MB` | `1024` | Maximum size of one upload request |
| `APPS_URL` | `https://github.com/DanielPereod/opdshelf/releases/download` | Where the panel's Android app and KOReader plugin downloads come from |
| `APPS_CHANNEL` | `latest` (`beta` in the `:beta` image) | Which releases those downloads use: `latest` (from `main`) or `beta` |
| `DATA_DIR` | `BOOKS_DIR/.opdshelf` | Where edited metadata, custom covers and the thumbnail cache are stored |
| `TZ` | `UTC` | Time zone the reading statistics count days in, e.g. `Europe/Madrid` |
| `WATCH` | `true` | Watch the books folder for changes. Set to `false` on network shares that do not report changes; the library is then rescanned when it is opened (a slow share is not scanned again for a few seconds, so many requests at once do not each walk the whole folder) and every `SCAN_INTERVAL` seconds |
| `SCAN_INTERVAL` | `600` | Seconds between full rescans, as a safety net for missed events (and the only periodic scan without `WATCH`) |
| `ARTICLES_FOLDER` | `Articles` | Folder of the books folder where articles saved from a web address go. The books in it are listed as articles |
| `RUST_LOG` | `info` | Log level (`debug`, `info`, `warn`...) |

Default extensions: `epub kepub pdf fb2 fbz mobi azw azw3 azw4 cbz cbr cb7 cbt djvu rtf txt html htm doc docx odt zip` (plus `.fb2.zip`).

Plain `.zip` files are listed only if they contain an FB2 book or look like a comic: an image with `ComicInfo.xml`, or multiple images with at most one text or metadata file per two images. This keeps source code and other mixed archives off the shelf. Use `.cbz` for comics that don't match this rule.

Hidden files and folders (starting with `.`) are ignored.

PDF metadata and covers need `pdfinfo` and `pdftoppm` (poppler), and CBR/CB7/CBT support needs `bsdtar` (libarchive). Both are included in the Docker image; when running from source, install `poppler-utils` and `libarchive-tools` (or your distribution's equivalents). Without them those files are still listed and downloadable.

---

## Releases and channels

| | Stable (`main`) | Beta (`beta`) |
|---|---|---|
| Docker image | `koalilla/opds-server:latest` | `koalilla/opds-server:beta` |
| Android app | [`android-latest`](https://github.com/DanielPereod/opdshelf/releases/tag/android-latest) | [`android-beta`](https://github.com/DanielPereod/opdshelf/releases/tag/android-beta) |
| KOReader plugin | [`koreader-latest`](https://github.com/DanielPereod/opdshelf/releases/tag/koreader-latest) | [`koreader-beta`](https://github.com/DanielPereod/opdshelf/releases/tag/koreader-beta) |

When only the KOReader plugin and its supporting tests, documentation or release workflows change, CI tests the plugin and release scripts and publishes the ZIP for that channel. Android, Docker and Linux packages keep their previous versions.

Stable server builds from `main` get a separate [GitHub release](https://github.com/DanielPereod/opdshelf/releases) after CI passes. Each release includes both Linux archives, the APK, the KOReader plugin and SHA-256 checksums. **Settings → About** shows the server package version followed by the UTC commit date and short commit hash, for example `2.0.0 (2026.12.13-1234567)`. Look for tag `v2026.12.13-1234567` to find that stable build.

New features land in `beta` first. Beta images show the same build information without creating a stable release. The app links above always follow their channel so clients can update independently. GitHub shows the original creation date for those rolling releases. Check the build identifier in their titles for the current files.

---

## Development

```bash
npm ci && npm run build   # or: npm run watch:css
cargo run                 # debug builds read views/ and static/ from disk
cargo test
luajit koreader/test/plugin_test.lua koreader/opdshelf.koplugin   # also library_test, browser_test
cargo fmt && cargo clippy --all-targets
```

Pull requests welcome! Open an issue first for feature discussions.

## License

MIT
