# Android app

[`android/`](../android) is an app for reading the library on Android, also offline. Download it from the web panel's devices page, or from the [`android-latest`](https://github.com/DanielPereod/opdshelf/releases/tag/android-latest) release.

- **My books**: the books on the phone, with a **Continue reading** card, filters (All, Reading, Not started, Finished, with counts), search, sorting and a ⋮ menu on every book. Long press to select several and mark them finished or remove them. A line above the books shows today's reading and the streak, and opens the **statistics**.
- **Library** opens at startup and shows the full server catalog, including books you have not downloaded. Tap the download arrow on a cover or in a list row to save a book for offline reading. A check mark identifies books already on the device. Open **Shelves** to browse by reading state, author, series, folder or format. You can also find recent additions and books with missing details. Search within a shelf or long press a book to select several for download or moving. When offline, the library shows the last saved catalog. Open downloaded books from **My books**.
- **Folders** appear in the sidebar. Open a folder to create a subfolder or upload books there. Use the folder menu to rename, move or delete an empty folder.
- **Share to OPDShelf** from Files, mail or a browser to upload books to a chosen folder. Share a web page to save its text and pictures as an EPUB in **Library → Articles**.
- **Book details** show reading progress and highlights. In **Edit**, look up an ISBN, change the metadata or replace the cover. You can restore the details from the original file.
- **Highlights** brings passages from different books together for review. Open a book's highlights to see its notes in context.
- **Settings** lets you inspect device progress, manage API keys, review possible duplicates and see server information. The editing and maintenance screens require the corresponding server APIs described in [Sync](sync.md).
- **Reader** built on [Readium](https://readium.org): light, sepia and dark themes (the bars follow them), fonts, margins, justification, brightness, minutes left in the chapter, contents, bookmarks, search inside the book, previous/next chapter, volume keys to turn pages and the screen kept on while reading.
- **Sync**: the position is saved on the phone and sent to the server when there is a connection, so it is shared with KOReader and the web reader. When a book was read further on another device, it opens there and says so. Select text and choose **Set as last position** to pin a sentence, as in KOReader: a bar and a flag before its first word show where it is until you set another one. The last page of a book saves 100 %, so it counts as finished everywhere.
- Mark a book as finished by hand, from the menu or its details. The mark is sent to the server (later, if offline), so the book is finished in the web panel too; books marked as read or unread in the panel follow on the phone. The newest mark wins.
- **Statistics**: time read today, the streak of days, the last 30 days day by day, books finished per month and the most read books, from the reading on every device. The last numbers fetched are shown offline.
- **KOReader**: the app's Settings point to the OPDShelf plugin for KOReader, downloaded from the web panel (Settings › Apps and connections).
- **Updates**: when the server's channel (stable or beta) has a newer version, the app offers it once in a while, downloads it from the server and opens Android's installer (the first time Android asks to allow installing apps from OPDShelf). **Later** leaves it alone for three days; **Settings → About** always shows the update or a **Check for updates** button. A copy of the APK in `DATA_DIR/apps` is only offered if `opdshelf.apk.json` next to it gives its version (`{"version": 1745123, "name": "…"}`).
- Works with large fonts (up to 200 %), in landscape and on tablets, and follows the system theme or a chosen one.
- EPUB positions are KOReader xpointers, worked out with the same script as the web reader.

In the app's **Settings**, enter the server address (`192.168.1.10:3000` or `https://books.example.com`), OPDShelf's username and password, and a name for the device.

To build it you need JDK 17 or newer and the Android SDK (platform 37):

```sh
cd android
./gradlew assembleRelease   # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest
```

Builds without a release key are signed with a test key kept in the repository (`android/app/opdshelf-test.keystore`), so a newer test APK installs over an older one. CI builds one on every pull request; download it from the run's artifacts. Since the test key is public, those APKs are for testing only. They install as a separate app, "OPDShelf test" (`io.github.danielpereod.opdshelf.test`), next to the real one: Android won't update an app with an APK signed with another key, so sharing the package would block the real app's updates until it was uninstalled.

## Publishing a release

Pushing a tag like `android-v1.2.0` builds the APK, signs it with the private release key and publishes it in GitHub Releases as `opdshelf-1.2.0.apk`. The version code comes from the tag (1.2.0 → 10200), so each release installs over the previous one.

Besides those versioned releases, every push to `main` or `beta` that touches the app publishes a build to the `android-latest` or `android-beta` release, which is what the web panel offers. Its version code comes from the commit date, so each build installs over the previous one, and it is signed with the release key when the repository has one (otherwise with the test key, as the separate test app).

The release key is set up once. Create it and keep a copy of the file and its password somewhere safe: without them, later versions can no longer update the installed app.

```sh
keytool -genkeypair -keystore opdshelf-release.keystore -alias opdshelf \
  -keyalg RSA -keysize 4096 -validity 36500
gh secret set ANDROID_KEYSTORE_BASE64 < <(base64 -w0 opdshelf-release.keystore)
gh secret set ANDROID_KEYSTORE_PASSWORD   # the password chosen above
gh secret set ANDROID_KEY_PASSWORD        # the same password, unless a different one was given for the key
gh secret set ANDROID_KEY_ALIAS --body opdshelf
```

Then:

```sh
git tag android-v1.0.0 && git push origin android-v1.0.0
```

Without those secrets the release workflow stops instead of publishing an APK signed with the public test key.
