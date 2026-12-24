# Reading progress sync

The web reader saves where you are on the server, so a book opens at the same place in any browser. While offline it keeps reading from a local copy and sends the position when the connection is back. Positions are stored in `DATA_DIR/progress.json`.

A page number means a different place on every screen size, so EPUB positions point to a place in the text instead. To pin the exact sentence you stopped at, select it in the EPUB reader and choose **Set as last position**; other devices open the book on that sentence. The web reader and Android app mark the first word with a bar and a pin. KOReader underlines the word and adds a bar beside it and an arrow in the margin when space allows. The mark stays until you set another one, even if you keep reading.

Which position wins:
- The most recent one, by when it was read (not when it reached the server), so a position saved offline earlier does not replace newer reading done elsewhere.
- A device that sends again the position it already had (readers do this when they close or sleep) has not moved, so it does not undo reading done meanwhile on another device.
- The last 30 positions of each book are kept.

## Highlights and notes

Highlights and notes sync between the web reader, the Android app and KOReader, in both directions.

A **highlight** colours its words and can carry a note. A **note** can also go on some words without highlighting them: it is marked with a thin dotted line under the words instead, in the colour of the text. Choose **Note** after selecting text for a note, or a colour for a highlight; the switch **Highlight the words** in the note editor turns one into the other.

Notes are written in Markdown, with an editor that formats as you type, like Notion: `# ` makes a heading, `- ` a list, `1. ` a numbered list, `[] ` a to-do, `> ` a quote, ```` ``` ```` code and `---` a line; `**bold**`, `*italics*`, `~~struck~~` and `` `code` `` are formatted when closed. Type `/` for a menu of blocks, select text for a small bar to format it, and press Ctrl+Enter to save. In the Android app a bar under the editor does the same with a tap. Notes are kept as Markdown, so exports and KOReader show them as they are.


- **Web reader**: select text to pick a colour (it highlights at once), add a **Note**, copy it or make it the last position. Click a highlight to change its note or colour, or delete it. The highlighter button in the bar opens the book's highlights beside the page.
- **Android app**: select text and choose **Highlight** or **Note**; tap a highlight to edit it. The contents sheet has a **Highlights** tab, and the book's page lists them too.
- **KOReader**: highlight as usual (a note made in KOReader is a highlight with a note); notes made elsewhere show underlined, and stay notes unless their style is changed in KOReader; the plugin sends new, changed and deleted highlights a couple of seconds later and draws the ones made elsewhere. They show in KOReader's own bookmarks list (**Tools → OPDShelf → Highlights and notes**). **Sync highlights and notes** in the same menu turns it off.
- **The book's page** in the web panel has a **Highlights** tab: grouped by chapter in reading order, with search, filters (highlights, notes, by colour and "with a note"), editing, a link that opens the reader right at each highlight, and export to Markdown or JSON.

Each highlight has an id made where it was created, so every device edits the same one; the most recent change of each highlight wins and deletions reach devices that were offline. While a book is open, changes arrive live in the web reader and KOReader (the Android app checks every 30 seconds). Highlights are kept in `DATA_DIR/annotations.json`.

A highlight is stored with KOReader's xpointers of its start and end, the text, the words around it and, from the web, the EPUB CFI. When a device cannot follow the xpointers (another copy of the book, or a reader that splits the text differently) it finds the text instead. Highlights in PDFs and comics sync and are listed everywhere, but only drawn in the reader they were made in.

## Reading statistics

**Statistics** in the web panel shows the time read today and on each of the last 30 days, the streak of days in a row with some reading, the books finished per month and the most read books. On Kindle, open **Statistics** in the bottom bar to see reading time, the current streak and finished books. Other KOReader devices show today's minutes and the streak in the home screen header.

They are worked out from the positions the devices send: the time between two page turns of the same device in the same book counts as reading, unless it is over 10 minutes, which starts a new session. A book counts as finished at 99 %, or when it is marked as read in the panel or as finished in the Android app (and no longer once it is marked as unread). Days follow the server's time zone (`TZ`). Only a daily summary is kept, in `DATA_DIR/stats.json`; on the first start it is filled from the positions already saved. Reading done offline counts only once its positions reach the server one by one, so pages read in KOReader without a connection are not counted.

`GET /api/stats` returns the panel's summary and `GET /api/stats/today` today's seconds, sessions and streak; `?date=2026-11-15` asks for the device's own day instead of the server's (the KOReader plugin does, so its tiles follow the device's clock).

## KOReader

Install the OPDShelf plugin from [`koreader/opdshelf.koplugin`](../koreader/opdshelf.koplugin): copy the `opdshelf.koplugin` folder into KOReader's `plugins` folder (`.adds/koreader/plugins` on Kobo, `koreader/plugins` on Kindle and in Android's storage) and restart KOReader. The zip downloaded from the panel (**Settings → Apps and connections**) comes set up with the server's address and login, read once and deleted on the first start. Otherwise, in **Tools → OPDShelf → Server** enter the server address and OPDShelf's username and password. If Progress sync already pointed to `…/kosync`, the address and username are filled in.

**Live sync.** The plugin syncs with its own protocol, not KOReader's Progress sync (which it offers to turn off):

- The position is sent a few seconds after each page turn, when the book is closed and when the device goes to sleep. Without a connection it is kept and sent, with the time it was read, once back online.
- While a book is open the plugin keeps a connection to the server (`/api/progress/events`), so reading done on the phone or in the browser reaches the Kobo at once, and the other way round.
- Positions sent while offline carry the device's clock at sending time, so the server can correct e-readers whose clock is wrong before comparing them.

**Conflicts.** When the server has a position from another device:

| Situation | What happens |
|-----------|--------------|
| The other device is further ahead | KOReader goes there and says from where (**When another device is further ahead** can ask instead, or stay) |
| The other device is behind | It asks before going back |
| You are turning pages right now | It never moves the page under you: it asks |
| Both devices read since they last synced (for example one offline) | It shows both positions and lets you choose; the one you keep becomes the latest everywhere |
| A sentence was set as last position on another device | It offers to go there, highlights it for a moment and marks the point on the page until another one replaces it |

In an EPUB, hold a word or select a passage and choose **Set as last position**. To return to it later, use **Tools → OPDShelf → This book → Go to the last position set** or assign the action to a gesture. KOReader's **Go back to previous location** takes you back to the page you came from. **Go to where another device left it** lists each device's latest position.

**Plugin updates.** A versioned copy checks for updates from the file browser. If the device starts offline, the check runs when it connects. For a manual check, choose **Tools → OPDShelf → Status and updates → Check for updates**. Restart KOReader after installation.

**Library.** **Tools → OPDShelf → Library** (also a gesture action) browses the server's catalog with covers, as a list or a grid, by recent books, folders, authors and series, with search. Tap a book for its cover, series, subjects and description, and to download it or download and read it; a long press downloads it straight away. Downloaded books are marked, with how far they were read. Books go to the download folder chosen in the menu. Downloads run in the background, so the screen keeps refreshing on e-ink devices such as Kindle and a tap on the message cancels them.

**Home screen.** OPDShelf opens at startup and after closing a book. Pull down to refresh or swipe down from the top edge for KOReader's menu. The file browser's home button returns to OPDShelf. To change the startup screen, use **Tools → OPDShelf → Settings → Show the home screen at start** or **File browser → Settings → Start with**.

On Kindle and in the KOReader emulator, tap the current book at the top to resume reading. The progress bar shows where you left off and indicates when another device is further ahead. Use the bottom bar to switch sections.

- **Home** shows **In progress**, **New**, **Series** and **Articles**. The button at the right switches between covers and a list. Swipe horizontally to change pages.
- **My library** includes books on the device and on the server. Filter by download status, author or series, or tap the magnifying glass to search.
- **Folders** groups books by their top-level folder. Open a group to review its contents and confirm a download of the missing books. Cancelling a download stops the remaining queue.
- **Statistics** shows the last 30 days of reading and recently finished books.
- The menu at the bottom right opens the file browser, KOReader controls, OPDShelf settings and update status.

The last catalog is cached separately from account settings for offline browsing. The catalog belongs to the configured server and username. The shelf remembers grid and list preferences independently for Home and My library.

On other KOReader devices the home screen shows the clock, Wi-Fi, battery and reading statistics above the current book, **Started** and the newest books. Use the bottom tabs for Home, Library, Search, Files and More. **See all** lists all started books.

The plugin's texts follow KOReader's language; it includes Spanish.

Books are matched by KOReader's partial MD5 of the file, so a position follows a book that is renamed or moved. KOReader's EPUB positions (xpointers) and the web reader's are translated in the browser, with the surrounding text saved alongside to find the place again if the two disagree.

KOReader's own **Progress sync** also works without the plugin: set its custom server to `https://your-server/kosync` and log in with OPDShelf's username and password (keep **Document matching method** on **Binary**). It only syncs when opening and closing books, and sends the top of the page.

## Progress API

| Method | URL | Content |
|--------|-----|---------|
| `GET` | `/api/progress/<document>` | `current` position and `history` of a book, the last `point` set by hand (`manual`, kept even when more than 30 positions came after it), its `mark`, and where it is at (`status`: `finished`, `reading` or `null`, and `status_at`) |
| `PUT` | `/api/progress/<document>` | Save a position: `progress`, `percentage` (0–1), `device`, `device_id`, and optionally `cfi`, `context` (`before`, `after`, `selected`), `manual`, `timestamp` (Unix seconds, when it was read) and `sent_at` (the device's clock when sending, to correct a wrong clock). Answers the `current` position, whether yours was `accepted` (false when a newer one from another device won) and `server_time` |
| `GET` | `/api/progress` | The `current` position of every book that has one, newest first, with the `path` and `title` of the book (`null` when the file is not in the library), where each one is at (`status`: `finished`, `reading`, or `null` when it was marked as unread after its last position; `status_at`), the read/unread `marks` (`document`, `path`, `title`, `state`, `at`), the marks that were `cleared` and when (`document`, `at`, kept for 400 days), and `finished_at`, the share of the book (0.99) from which it counts as finished. Clients use this status instead of working it out themselves |
| `PUT` | `/api/marks` | Mark books as read or unread, which the web panel shows as finished or not started and the Android app as finished or not: `state` (`read`, `unread`, or `null` to clear: a book that was never marked finished, or is below `finished_at`, goes back to showing how far it was read), and the books as `paths` in the library or `documents` ids. Optionally `at` (Unix seconds, when it was marked) and `sent_at` (the device's clock when sending): a newer mark of the same book is then kept. Answers each book's mark afterwards in `marks`, by document id. Positions are not changed |
| `GET` | `/api/progress/events` | Server-sent events: `hello` (`server_time`), then `progress` (`document`, `current`) on every change of a book's current position, `annotations` (`document`, `annotations`) with the highlights that changed, `marks` (`document`, `mark`: `{state, at}` or `null`) when a book is marked as read or unread, `bookmarks` (`document`, `annotations`) when the bookmarks of the web readers change, `library` when books or folders were added, moved, edited or removed (not sent when `documents` is given), and `resync` if some were missed. `?documents=<id>,<id>` limits it to those books. Adding `&device_id=<id>&device=<name>` shows the device as connected in the web panel while the stream is open |
| `GET` | `/api/devices` | Every device that saved a position or is listening: `device_id`, `device`, `last_seen`, `live`, `connections`, number of `books` and `positions`, and its `recent` books with their percentage |
| `DELETE` | `/api/devices/<device_id>` | Forget a device: removes its positions. Needs the panel's `X-CSRF-Token` header |
| `GET` | `/api/annotations/<document>` | Every highlight and note of a book in reading order: `id`, `kind` (`highlight`, or `note` for a note on words that are not highlighted), `text`, `note` (Markdown), `color` (`yellow`, `orange`, `red`, `purple`, `blue`, `cyan`, `green`, `olive`, `gray`), `style` (`lighten`, `underscore`, `strikeout`, `invert`), `pos0`, `pos1`, `cfi`, `context`, `chapter`, `page`, `percentage`, `created`, `updated`, `device`, `device_id`. Deleted ones come as `{id, deleted: true, updated}` |
| `PUT` | `/api/annotations/<document>` | Send new, changed or deleted highlights: `annotations`, `device`, `device_id`, `sent_at`. A highlight sent without `kind` keeps the kind the server has (a highlight if it is new); notes are stored with the `underscore` style, how KOReader shows them. The newest change of each one wins (times are corrected with `sent_at`, so keep them in the device's clock). Answers every highlight of the book, `server_time`, and `rejected`: the ids of the changes sent that lost against a newer one, whose server version the device should take without comparing times |
| `GET` | `/api/annotations` | Books with highlights, last changed first: `document`, `highlights`, `notes`, last `updated`, and the book's `path`, `title`, `authors`, `cover` (the relative URL of the cover, `/cover/<path>`, or `null`), `status` (`finished`, `reading` or `null`) and current `percentage` (`null` without a position). The fields of the book are `null` when its file is not in the library |
| `GET` | `/api/annotations/<document>/export` | The highlights and notes as a file: Markdown by chapter (a highlight as a quote with its note below; a note first, with the words it is about below), or JSON with `?format=json` |
| `GET` | `/api/highlights` | Every highlight of the library, newest first, each with its `document`, `path`, `title` and `authors` |
| `GET` | `/api/highlights/review?date=YYYY-MM-DD` | The daily review: 5 highlights at random, from different books when possible, the same all day on every device |
| `GET` | `/api/highlights/export` | Every book's highlights in one file: Markdown, or JSON with `?format=json` |
| `*` | `/kosync/...` | KOReader sync protocol (`users/auth`, `syncs/progress`) |
| `GET` | `/api/books` | The library catalog in JSON, newest first: `books` array with each item's stable `document` id (the same id used by `/api/progress`, `/api/annotations` and `/api/highlights`), `path`, `folder`, `title`, `authors`, `series`, `series_index`, `language`, `publisher`, `date`, `isbn`, `identifier`, `description`, `tags`, `format`, `mime`, `size`, `modified` (Unix seconds), `is_article`, `readable`, `edited`, `has_cover`, `cover_version` (changes with the cover), `cover_url` and `thumb_url`. Optional filters: `?kind=books\|articles\|all` (default `all`), `?folder=<path>` (direct contents of a relative folder, `""` for the root) and `?q=<search>` |
| `GET` | `/api/books/<document>` | One book or article from the catalog by its `document` id, with the same fields as `/api/books` (useful to refresh a single entry after a `library` event on `/api/progress/events`) |
| `GET` | `/api/stats` | Reading statistics summary (`today`, `streak`, `days`, `chart`, `period`, `top_books`, `finished`). Optional `?range=7d\|30d\|12m\|all` (default `30d`) |
| `GET` | `/api/stats/today` | Today's reading `seconds`, `sessions` and `streak`. Optional `?date=YYYY-MM-DD` for the client's local day |
| `GET` | `/api/books/edit?path=<path>` | The details of a book as the edit form shows them: `fields`, `isbn`, `edited` and `cover_url`. Needs a session or the admin user, as the rows below |
| `POST` | `/api/books/edit` | Save a book's details, as a `multipart/form-data` form: `path`, every one of the `fields` (`seriesIndex` as `series_index`; one left out goes back to the file's own), and `cover` (an image), `cover_url` (from the ISBN lookup) or `remove_cover=1`. Needs the `X-CSRF-Token` header |
| `POST` | `/api/books/reset` | Drop the edits of a book: `{"path": "…"}` |
| `GET` | `/api/maintenance` | Possible duplicates (`groups`) and saved data of books that are gone (`orphans`) |
| `POST` | `/api/maintenance` | `{"action": "dismiss", "key": "…"}` (a group is not duplicates), `{"action": "undismiss"}` or `{"action": "clean", "what": "metadata\|covers\|progress\|highlights\|bookmarks\|marks\|all"}`. Answers as `GET` |
| `GET` | `/api/server` | The server's `version`, `channel`, folders, `read_only`, `articles_folder`, accepted `formats` and `csrf`, the token for `X-CSRF-Token` |
| `GET` | `/api/keys` | The API keys: `id`, `name`, `created` and `last_used` (Unix seconds, `null` if never used). Needs a session or the admin user |
| `POST` | `/api/keys` | Make a key: `{"name": "…"}`. Answers the `key` and, only this once, its `secret`. Needs the panel's `X-CSRF-Token` header |
| `DELETE` | `/api/keys/<id>` | Revoke a key. Needs the panel's `X-CSRF-Token` header |

## API keys

Another app (a notes app, a script, a dashboard or a connector) can read the library catalog, reading statistics, highlights, positions and covers without the admin password, with a read-only key. Make one in **Settings › Apps and connections › API keys**: the key (`opds_…`) is shown only once, with a button to copy it, and the list shows when each key was made and last used. Only the SHA-256 of each key is kept, in `DATA_DIR/api-keys.json`.

Send it in a header:

```
Authorization: Bearer opds_…
```

A key can only make `GET` and `HEAD` requests to:

- `/api/books` and `/api/books/<document>`
- `/api/stats` and `/api/stats/today`
- `/api/annotations`, `/api/annotations/<document>` and `/api/annotations/<document>/export`
- `/api/highlights`, `/api/highlights/review` and `/api/highlights/export`
- `/api/progress`, `/api/progress/<document>` and `/api/progress/events` (its live connection shows up on the devices page with the key's name)
- `/cover/<path>`, `/thumb/<path>` and `/info/<path>`

Anything else answers `403` with `{"error": "…", "code": "scope"}`. A key that is wrong or was revoked answers `401` with `{"error": "…", "code": "api_key"}`, without asking the browser for a password. A key makes no session, and changing the admin password does not affect it: it only stops working when it is revoked. Without `ADMIN_USERNAME` and `ADMIN_PASSWORD` the API stays open to anyone, with or without a key.

A typical connector polls `GET /api/annotations` every few minutes (or listens to the `annotations` events of `/api/progress/events`), and fetches `GET /api/annotations/<document>` for the books whose `updated` changed. Each highlight's `id` stays the same across edits, and deleted ones come with `deleted: true`. Links such as `/read/<path>#note=<id>` open the highlight in the web reader, with the person's own session.

`<document>` is KOReader's partial MD5 of the file. `progress` is an xpointer for reflowable books and the page number (from 1) for PDFs and comics.
