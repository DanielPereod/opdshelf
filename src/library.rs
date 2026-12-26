//! Scans BOOKS_DIR recursively and keeps a metadata cache keyed by path, size and mtime.

use chrono::{DateTime, Utc};
use serde::Serialize;
use std::collections::{BTreeSet, HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::SystemTime;
use walkdir::WalkDir;

use crate::metadata::{self, natural_cmp, BookMeta, CoverSource};
use crate::store::Store;
use crate::{archive, paths};

#[derive(Clone, Debug, Serialize)]
pub struct Book {
    /// Path relative to BOOKS_DIR, `/` separated. Also the book's identifier.
    pub path: String,
    pub folder: String,
    pub file_name: String,
    pub title: String,
    pub authors: Vec<String>,
    pub size: u64,
    #[serde(serialize_with = "serialize_date")]
    pub modified: DateTime<Utc>,
    pub mime: String,
    pub format: String,
    pub has_cover: bool,
    /// Whether the web reader can open it.
    pub readable: bool,
    /// Whether the metadata was edited in the admin panel.
    pub edited: bool,
    /// Whether it is in the articles folder: an article saved from a web address.
    pub article: bool,
    pub meta: BookMeta,
}

fn serialize_date<S: serde::Serializer>(date: &DateTime<Utc>, s: S) -> Result<S::Ok, S::Error> {
    s.serialize_str(&date.to_rfc3339_opts(chrono::SecondsFormat::Secs, true))
}

impl Book {
    pub fn author_line(&self) -> String {
        self.authors.join(", ")
    }

    pub fn cover_mime(&self) -> Option<&str> {
        self.meta.cover.as_ref().map(|c| c.mime())
    }

    fn matches(&self, terms: &[String]) -> bool {
        let haystack = format!(
            "{} {} {} {} {}",
            self.title,
            self.authors.join(" "),
            self.path,
            self.meta.subjects.join(" "),
            self.meta.series.as_deref().unwrap_or_default()
        )
        .to_lowercase();
        terms.iter().all(|t| haystack.contains(t))
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum SortMode {
    NameAsc,
    NameDesc,
    DateAsc,
    #[default]
    DateDesc,
}

impl SortMode {
    pub fn parse(value: Option<&str>) -> Self {
        match value {
            Some("name-asc") => Self::NameAsc,
            Some("name-desc") => Self::NameDesc,
            Some("date-asc") => Self::DateAsc,
            _ => Self::DateDesc,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::NameAsc => "name-asc",
            Self::NameDesc => "name-desc",
            Self::DateAsc => "date-asc",
            Self::DateDesc => "date-desc",
        }
    }

    /// Sorts books, or references to books.
    pub fn sort<B: std::borrow::Borrow<Book>>(self, books: &mut [B]) {
        books.sort_by(|a, b| {
            let (a, b) = (a.borrow(), b.borrow());
            let by_name = || by_title(a, b);
            match self {
                Self::NameAsc => by_name(),
                Self::NameDesc => by_name().reverse(),
                Self::DateAsc => a.modified.cmp(&b.modified).then_with(by_name),
                Self::DateDesc => b.modified.cmp(&a.modified).then_with(by_name),
            }
        });
    }
}

/// Title order, with the books of a series kept together in volume order:
/// a series sorts under its name, and its books by their position in it.
pub fn by_title(a: &Book, b: &Book) -> std::cmp::Ordering {
    fn key(book: &Book) -> &str {
        book.meta.series.as_deref().unwrap_or(&book.title)
    }
    let position = |book: &Book| book.meta.series.as_ref().and(book.meta.series_position());
    natural_cmp(key(a), key(b))
        .then_with(|| match (position(a), position(b)) {
            (Some(x), Some(y)) => x.total_cmp(&y),
            (Some(_), None) => std::cmp::Ordering::Less,
            (None, Some(_)) => std::cmp::Ordering::Greater,
            (None, None) => std::cmp::Ordering::Equal,
        })
        .then_with(|| natural_cmp(&a.title, &b.title))
        .then_with(|| a.path.cmp(&b.path))
}

/// Result of a scan: every book plus every folder (relative paths, sorted).
#[derive(Clone, Debug, Default)]
pub struct Snapshot {
    pub books: Vec<Book>,
    pub folders: Vec<String>,
}

impl Snapshot {
    /// A number that changes when a book or folder is added, removed, renamed or edited.
    pub fn signature(&self) -> u64 {
        use std::hash::{Hash, Hasher};
        let mut hasher = std::collections::hash_map::DefaultHasher::new();
        for book in &self.books {
            (
                &book.path,
                book.size,
                book.modified,
                &book.title,
                book.edited,
                book.has_cover,
            )
                .hash(&mut hasher);
        }
        self.folders.hash(&mut hasher);
        hasher.finish()
    }

    /// Every book that is not an article.
    pub fn library_books(&self) -> Vec<&Book> {
        self.books.iter().filter(|b| !b.article).collect()
    }

    /// The articles, apart from the books.
    pub fn articles(&self) -> Vec<&Book> {
        self.books.iter().filter(|b| b.article).collect()
    }

    pub fn search(&self, query: &str) -> Vec<&Book> {
        let terms: Vec<String> = query.to_lowercase().split_whitespace().map(str::to_string).collect();
        self.books.iter().filter(|b| b.matches(&terms)).collect()
    }

    /// Books directly inside `folder` (`""` for the root).
    pub fn in_folder(&self, folder: &str) -> Vec<&Book> {
        self.books.iter().filter(|b| b.folder == folder).collect()
    }

    /// Direct subfolders of `folder`.
    pub fn subfolders(&self, folder: &str) -> Vec<String> {
        self.folders
            .iter()
            .filter(|f| paths::parent(f) == folder)
            .cloned()
            .collect()
    }

    /// Number of books inside `folder`, including its subfolders.
    pub fn count_under(&self, folder: &str) -> usize {
        let prefix = format!("{folder}/");
        self.books
            .iter()
            .filter(|b| b.folder == folder || b.folder.starts_with(&prefix))
            .count()
    }

    pub fn authors(&self) -> Vec<(String, usize)> {
        let mut counts: HashMap<&str, usize> = HashMap::new();
        for author in self.books.iter().filter(|b| !b.article).flat_map(|b| &b.authors) {
            *counts.entry(author).or_default() += 1;
        }
        let mut authors: Vec<_> = counts.into_iter().map(|(a, c)| (a.to_string(), c)).collect();
        authors.sort_by(|a, b| natural_cmp(&a.0, &b.0));
        authors
    }

    /// Every series with its number of books, by name.
    pub fn series(&self) -> Vec<(String, usize)> {
        let mut counts: HashMap<&str, usize> = HashMap::new();
        for series in self
            .books
            .iter()
            .filter(|b| !b.article)
            .filter_map(|b| b.meta.series.as_deref())
        {
            *counts.entry(series).or_default() += 1;
        }
        let mut series: Vec<_> = counts.into_iter().map(|(s, c)| (s.to_string(), c)).collect();
        series.sort_by(|a, b| natural_cmp(&a.0, &b.0));
        series
    }

    pub fn in_series(&self, series: &str) -> Vec<&Book> {
        self.books
            .iter()
            .filter(|b| !b.article && b.meta.series.as_deref() == Some(series))
            .collect()
    }

    pub fn by_author(&self, author: &str) -> Vec<&Book> {
        self.books
            .iter()
            .filter(|b| !b.article && b.authors.iter().any(|a| a == author))
            .collect()
    }
}

struct CacheEntry {
    size: u64,
    modified: SystemTime,
    /// Cache rejected ZIPs too, so rescans don't reopen them on a network share.
    meta: Option<BookMeta>,
}

#[derive(Clone)]
pub struct Library {
    root: PathBuf,
    allowed_extensions: Arc<HashSet<String>>,
    cache: Arc<Mutex<HashMap<String, CacheEntry>>>,
    store: Store,
    snapshot: Arc<Mutex<Option<Arc<Snapshot>>>>,
    /// Set by the watcher and by admin changes; the next request rescans.
    dirty: Arc<AtomicBool>,
    /// Without a watcher every request rescans the folder.
    watching: Arc<AtomicBool>,
    scan_lock: Arc<tokio::sync::Mutex<()>>,
    /// Tells listeners (the live events) that the books or folders changed.
    changes: tokio::sync::broadcast::Sender<()>,
    /// What the last scan found, to tell whether the next one changed anything.
    signature: Arc<Mutex<u64>>,
    /// Scans finished so far, and when the last one ended and how long it took.
    scans: Arc<std::sync::atomic::AtomicU64>,
    last_scan: Arc<Mutex<Option<(std::time::Instant, std::time::Duration)>>>,
    /// The folder of the articles, if they have one.
    articles: Option<Arc<str>>,
}

/// A scan that took longer than this is not repeated for a while: on a network share a scan can
/// take many seconds, and every request waiting for the library would otherwise start its own.
const SLOW_SCAN: std::time::Duration = std::time::Duration::from_millis(500);
/// The longest a slow scan is reused.
const MAX_REUSE: std::time::Duration = std::time::Duration::from_secs(30);

impl Library {
    pub fn new(root: PathBuf, allowed_extensions: HashSet<String>, store: Store) -> Self {
        Self {
            root,
            allowed_extensions: Arc::new(allowed_extensions),
            cache: Arc::default(),
            store,
            snapshot: Arc::default(),
            dirty: Arc::new(AtomicBool::new(true)),
            watching: Arc::default(),
            scan_lock: Arc::default(),
            changes: tokio::sync::broadcast::channel(16).0,
            signature: Arc::default(),
            scans: Arc::default(),
            last_scan: Arc::default(),
            articles: None,
        }
    }

    /// Books inside `folder` (a path relative to the root) are articles.
    pub fn with_articles(mut self, folder: &str) -> Self {
        self.articles = paths::sanitize(folder).map(Arc::from);
        self
    }

    /// The folder of the articles, relative to the root.
    pub fn articles_folder(&self) -> Option<&str> {
        self.articles.as_deref()
    }

    /// A message each time a scan finds the library different from the one before.
    pub fn subscribe(&self) -> tokio::sync::broadcast::Receiver<()> {
        self.changes.subscribe()
    }

    pub fn store(&self) -> &Store {
        &self.store
    }

    pub fn watching(&self) -> bool {
        self.watching.load(Ordering::SeqCst)
    }

    pub fn set_watching(&self, watching: bool) {
        self.watching.store(watching, Ordering::SeqCst);
    }

    /// Marks the cached snapshot as stale.
    pub fn invalidate(&self) {
        self.dirty.store(true, Ordering::SeqCst);
    }

    /// Whether the last scan was slow and ended recently enough to be used again (for twice as long
    /// as it took, up to half a minute). Without a watcher this is what keeps many requests from
    /// each walking the whole folder one after the other.
    fn recent_slow_scan(&self) -> bool {
        self.last_scan
            .lock()
            .unwrap()
            .is_some_and(|(ended, took)| took >= SLOW_SCAN && ended.elapsed() < (took * 2).min(MAX_REUSE))
    }

    fn cached_snapshot(&self) -> Option<Arc<Snapshot>> {
        let fresh =
            !self.dirty.load(Ordering::SeqCst) && (self.watching.load(Ordering::SeqCst) || self.recent_slow_scan());
        fresh.then(|| self.snapshot.lock().unwrap().clone()).flatten()
    }

    /// Current state of the library, rescanning only when something changed.
    pub async fn snapshot(&self) -> Arc<Snapshot> {
        match self.cached_snapshot() {
            Some(snapshot) => snapshot,
            None => self.refresh().await,
        }
    }

    /// Rescans the books folder.
    pub async fn refresh(&self) -> Arc<Snapshot> {
        let seen = self.scans.load(Ordering::SeqCst);
        let _guard = self.scan_lock.lock().await;
        // Another request may have finished a scan while this one waited: that one is used, unless
        // something was changed since it began (which marks the library as dirty)
        if let Some(snapshot) = self.cached_snapshot() {
            return snapshot;
        }
        if self.scans.load(Ordering::SeqCst) != seen && !self.dirty.load(Ordering::SeqCst) {
            if let Some(snapshot) = self.snapshot.lock().unwrap().clone() {
                return snapshot;
            }
        }
        self.dirty.store(false, Ordering::SeqCst);
        let started = std::time::Instant::now();
        let lib = self.clone();
        let snapshot = Arc::new(
            tokio::task::spawn_blocking(move || lib.scan_blocking())
                .await
                .unwrap_or_default(),
        );
        *self.snapshot.lock().unwrap() = Some(snapshot.clone());
        *self.last_scan.lock().unwrap() = Some((std::time::Instant::now(), started.elapsed()));
        self.scans.fetch_add(1, Ordering::SeqCst);
        let signature = snapshot.signature();
        let changed = std::mem::replace(&mut *self.signature.lock().unwrap(), signature) != signature;
        if changed {
            // Nobody listening is fine
            let _ = self.changes.send(());
        }
        snapshot
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    /// Whether files can be added to the books folder: false when it is on a
    /// read-only mount or share, or this process may not write to it. Checked
    /// by creating and removing a hidden file, which the scans skip.
    pub fn writable(&self) -> bool {
        let probe = self.root.join(".opdshelf-write-check");
        match std::fs::OpenOptions::new().write(true).create_new(true).open(&probe) {
            Ok(_) => {
                let _ = std::fs::remove_file(&probe);
                true
            }
            // Left behind by a check that was cut short
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => std::fs::remove_file(&probe).is_ok(),
            Err(_) => false,
        }
    }

    pub fn is_allowed(&self, rel: &str) -> bool {
        let ext = paths::extension(rel);
        self.allowed_extensions.contains(&ext) || (ext == "fb2.zip" && self.allowed_extensions.contains("zip"))
    }

    /// Absolute path of an existing, allowed book.
    pub fn book_path(&self, rel: &str) -> Option<(String, PathBuf)> {
        let rel = paths::sanitize(rel)?;
        let path = self.root.join(&rel);
        (self.is_allowed(&rel) && path.is_file()).then_some((rel, path))
    }

    /// Absolute path of an existing folder (`""` is the root).
    pub fn folder_path(&self, rel: &str) -> Option<(String, PathBuf)> {
        if rel.trim_matches('/').is_empty() {
            return Some((String::new(), self.root.clone()));
        }
        let rel = paths::sanitize(rel)?;
        let path = self.root.join(&rel);
        path.is_dir().then_some((rel, path))
    }

    pub async fn scan(&self) -> Snapshot {
        Snapshot::clone(&*self.snapshot().await)
    }

    pub async fn book(&self, rel: &str) -> Option<Book> {
        let (rel, path) = self.book_path(rel)?;
        let lib = self.clone();
        tokio::task::spawn_blocking(move || {
            let stat = std::fs::metadata(&path).ok()?;
            lib.load(&rel, &path, &stat)
        })
        .await
        .ok()
        .flatten()
    }

    /// Keeps the metadata read from the files of a book, or of every book in
    /// a folder, that moved to a new path: the files are the same.
    pub fn rename_cached(&self, from: &str, to: &str) {
        let mut cache = self.cache.lock().unwrap();
        let moved: Vec<(String, String)> = cache
            .keys()
            .filter_map(|k| paths::relocate(k, from, to).map(|n| (k.clone(), n)))
            .collect();
        for (old, new) in moved {
            if let Some(entry) = cache.remove(&old) {
                cache.insert(new, entry);
            }
        }
    }

    pub fn forget(&self, rel: &str) {
        self.cache.lock().unwrap().remove(rel);
    }

    fn scan_blocking(&self) -> Snapshot {
        if let Err(err) = std::fs::create_dir_all(&self.root) {
            tracing::error!("cannot create {}: {err}", self.root.display());
            return Snapshot::default();
        }

        let mut books = Vec::new();
        let mut seen = HashSet::new();
        let mut folders = BTreeSet::new();
        let walker = WalkDir::new(&self.root)
            .follow_links(true)
            .min_depth(1)
            .into_iter()
            .filter_entry(|e| !paths::is_ignored(&e.file_name().to_string_lossy()));

        for entry in walker {
            let entry = match entry {
                Ok(entry) => entry,
                Err(err) => {
                    tracing::warn!("skipping unreadable entry: {err}");
                    continue;
                }
            };
            let Ok(rel) = entry.path().strip_prefix(&self.root) else {
                continue;
            };
            let Some(rel) = rel.to_str().map(|r| r.replace('\\', "/")) else {
                tracing::warn!("skipping non UTF-8 path {}", entry.path().display());
                continue;
            };
            if entry.file_type().is_dir() {
                folders.insert(rel);
            } else if self.is_allowed(&rel) {
                if let Ok(stat) = entry.metadata() {
                    if let Some(book) = self.load(&rel, entry.path(), &stat) {
                        books.push(book);
                    }
                    seen.insert(rel);
                }
            }
        }

        self.cache.lock().unwrap().retain(|path, _| seen.contains(path));

        Snapshot {
            books,
            folders: folders.into_iter().collect(),
        }
    }

    /// Metadata read from the file itself, without the edits made in the admin panel.
    pub async fn file_meta(&self, rel: &str) -> Option<BookMeta> {
        let (rel, path) = self.book_path(rel)?;
        let lib = self.clone();
        tokio::task::spawn_blocking(move || {
            let stat = std::fs::metadata(&path).ok()?;
            lib.raw_meta(&rel, &path, &stat)
        })
        .await
        .ok()
        .flatten()
    }

    fn raw_meta(&self, rel: &str, path: &Path, stat: &std::fs::Metadata) -> Option<BookMeta> {
        let modified = stat.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        let size = stat.len();
        if let Some(entry) = self.cache.lock().unwrap().get(rel) {
            if entry.size == size && entry.modified == modified {
                return entry.meta.clone();
            }
        }
        let meta = metadata::read_book_metadata(path);
        self.cache.lock().unwrap().insert(
            rel.to_string(),
            CacheEntry {
                size,
                modified,
                meta: meta.clone(),
            },
        );
        meta
    }

    fn load(&self, rel: &str, path: &Path, stat: &std::fs::Metadata) -> Option<Book> {
        let modified = stat.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        let size = stat.len();
        let mut meta = self.raw_meta(rel, path, stat)?;
        // A custom cover must not change whether a ZIP is a comic.
        let readable = is_readable(rel, &meta);

        let edited = match self.store.get(rel) {
            Some(edit) => {
                edit.apply(&mut meta);
                true
            }
            None => false,
        };

        let mime = mime_for(rel);
        Some(Book {
            readable,
            edited,
            article: self.articles.as_deref().is_some_and(|f| paths::is_within(rel, f)),
            path: rel.to_string(),
            folder: paths::parent(rel).to_string(),
            file_name: paths::file_name(rel).to_string(),
            title: meta.title.clone().unwrap_or_else(|| paths::stem(rel)),
            authors: meta.authors.clone(),
            size,
            modified: modified.into(),
            format: format_label(rel),
            has_cover: meta.cover.is_some(),
            mime,
            meta,
        })
    }
}

/// Formats the web reader can display.
fn is_readable(rel: &str, meta: &BookMeta) -> bool {
    match paths::extension(rel).as_str() {
        "epub" | "kepub" | "pdf" | "txt" | "cbz" => true,
        // Of the accepted ZIPs, only comics have page images; FB2 books don't.
        "zip" => matches!(meta.cover, Some(CoverSource::ZipEntry { .. })),
        ext if archive::is_archive_comic(&format!("x.{ext}")) => archive::bsdtar_available(),
        _ => false,
    }
}

pub fn mime_for(rel: &str) -> String {
    match paths::extension(rel).as_str() {
        "epub" | "kepub" => "application/epub+zip",
        "fb2" => "application/x-fictionbook+xml",
        "fb2.zip" | "fbz" => "application/x-zip-compressed-fb2",
        "cbz" => "application/vnd.comicbook+zip",
        "cbr" => "application/vnd.comicbook-rar",
        "cb7" => "application/x-cb7",
        "cbt" => "application/x-cbt",
        "mobi" => "application/x-mobipocket-ebook",
        "azw" | "azw3" | "azw4" => "application/vnd.amazon.ebook",
        "djvu" => "image/vnd.djvu",
        _ => return mime_guess::from_path(rel).first_or_octet_stream().to_string(),
    }
    .to_string()
}

fn format_label(rel: &str) -> String {
    match paths::extension(rel).as_str() {
        "fb2.zip" | "fbz" => "FB2".into(),
        "kepub" => "EPUB".into(),
        "htm" => "HTML".into(),
        ext => ext.to_uppercase(),
    }
}

pub fn format_size(bytes: u64) -> String {
    let units = ["B", "KB", "MB", "GB", "TB"];
    let mut size = bytes as f64;
    let mut unit = 0;
    while size >= 1024.0 && unit < units.len() - 1 {
        size /= 1024.0;
        unit += 1;
    }
    // Like formatBytes in static/app/common.js: no decimals for bytes or from 100 up
    let digits = if unit == 0 || size >= 100.0 { 0 } else { 1 };
    format!("{size:.digits$} {}", units[unit])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::DEFAULT_EXTENSIONS;

    fn library(dir: &Path) -> Library {
        Library::new(
            dir.to_path_buf(),
            DEFAULT_EXTENSIONS.iter().map(|e| e.to_string()).collect(),
            Store::open(&dir.join(".opdshelf")),
        )
    }

    #[tokio::test]
    async fn scans_subfolders_and_filters_extensions() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("Saga/Tomo 1")).unwrap();
        std::fs::create_dir_all(dir.path().join(".hidden")).unwrap();
        std::fs::write(dir.path().join("root.pdf"), b"x").unwrap();
        std::fs::write(dir.path().join("Saga/Tomo 1/libro.txt"), b"x").unwrap();
        std::fs::write(dir.path().join("Saga/audio.mp3"), b"x").unwrap();
        std::fs::write(dir.path().join("Saga/metadata.opf"), b"x").unwrap();
        std::fs::write(dir.path().join(".hidden/secret.pdf"), b"x").unwrap();
        std::fs::write(dir.path().join(".dotfile.pdf"), b"x").unwrap();

        let snapshot = library(dir.path()).scan().await;
        let mut paths: Vec<_> = snapshot.books.iter().map(|b| b.path.as_str()).collect();
        paths.sort();
        assert_eq!(paths, vec!["Saga/Tomo 1/libro.txt", "root.pdf"]);
        assert_eq!(snapshot.folders, vec!["Saga", "Saga/Tomo 1"]);
        assert_eq!(snapshot.subfolders(""), vec!["Saga"]);
        assert_eq!(snapshot.count_under("Saga"), 1);
        assert_eq!(snapshot.in_folder("").len(), 1);
    }

    #[tokio::test]
    async fn plain_zips_must_be_comics_or_fb2_books() {
        use crate::metadata::tests::write_zip;
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        write_zip(
            &root.join("pages.ZIP"),
            &[
                ("issue/02.JPG", b"2"),
                ("issue/01.webp", b"1"),
                ("issue/credits.txt", b"credits"),
                ("__MACOSX/._01.webp", b"x"),
                (".DS_Store", b"x"),
                ("Thumbs.db", b"x"),
            ],
        );
        write_zip(
            &root.join("single.zip"),
            &[
                ("issue/ComicInfo.XML", b"<ComicInfo><Title>Strip</Title></ComicInfo>"),
                ("issue/page.png", b"1"),
            ],
        );
        let novel = b"<FictionBook><description><title-info><book-title>Novel</book-title></title-info>\
                      </description></FictionBook>";
        write_zip(&root.join("novel.zip"), &[("novel.FB2", novel)]);
        write_zip(&root.join("one.cbz"), &[("1.png", b"1")]);
        write_zip(&root.join("preview.zip"), &[("cover.jpg", b"1")]);
        write_zip(&root.join("empty.zip"), &[("ComicInfo.xml", b"<ComicInfo/>")]);
        write_zip(
            &root.join("notes.zip"),
            &[("notes.txt", b"x"), ("info.md", b"x"), ("a.jpg", b"x"), ("b.jpg", b"x")],
        );
        std::fs::write(root.join("broken.zip"), b"not a zip").unwrap();

        let lib = library(root);
        let snapshot = lib.scan().await;
        let mut names: Vec<_> = snapshot.books.iter().map(|b| b.file_name.as_str()).collect();
        names.sort();
        assert_eq!(names, ["novel.zip", "one.cbz", "pages.ZIP", "single.zip"]);
        let fb2 = lib.book("novel.zip").await.unwrap();
        assert_eq!(fb2.title, "Novel");
        assert!(!fb2.readable);
        let strip = lib.book("single.zip").await.unwrap();
        assert_eq!(strip.title, "Strip");
        assert!(strip.readable);
        let comic = lib.book("pages.ZIP").await.unwrap();
        assert!(comic.readable);
        assert_eq!(
            metadata::read_cover(&root.join("pages.ZIP"), &comic.meta.cover.unwrap()).unwrap(),
            b"1"
        );
        let edit = crate::store::MetaOverride {
            cover: Some("custom.jpg".into()),
            ..Default::default()
        };
        lib.store().set("pages.ZIP", edit).unwrap();
        assert!(lib.book("pages.ZIP").await.unwrap().readable);
    }

    #[tokio::test]
    async fn rejected_zips_are_cached_until_they_change() {
        use crate::metadata::tests::write_zip;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("archive.zip");
        let lib = library(dir.path());
        write_zip(&path, &[("data.json", b"{}")]);
        assert!(lib.scan().await.books.is_empty());
        assert!(lib.cache.lock().unwrap()["archive.zip"].meta.is_none());
        write_zip(&path, &[("01.jpg", b"1"), ("02.jpg", b"2")]);
        assert_eq!(lib.scan().await.books.len(), 1);
        write_zip(&path, &[("app.exe", b"x"), ("icon.png", b"x")]);
        assert!(lib.book("archive.zip").await.is_none());
        assert!(lib.scan().await.books.is_empty());
        std::fs::remove_file(path).unwrap();
        lib.scan().await;
        assert!(lib.cache.lock().unwrap().is_empty());
    }

    #[tokio::test]
    async fn the_folders_a_nas_adds_are_skipped() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("@eaDir/book.epub")).unwrap();
        std::fs::create_dir_all(dir.path().join("#recycle")).unwrap();
        std::fs::create_dir_all(dir.path().join("Saga/@eaDir")).unwrap();
        std::fs::write(dir.path().join("#recycle/deleted.epub"), b"x").unwrap();
        std::fs::write(dir.path().join("Saga/@eaDir/thumb.epub"), b"x").unwrap();
        std::fs::write(dir.path().join("Saga/real.epub"), b"x").unwrap();
        let snapshot = library(dir.path()).scan().await;
        assert_eq!(snapshot.folders, vec!["Saga"]);
        assert_eq!(
            snapshot.books.iter().map(|b| b.path.as_str()).collect::<Vec<_>>(),
            vec!["Saga/real.epub"]
        );
    }

    #[tokio::test]
    async fn without_a_watcher_a_slow_scan_is_reused_and_a_fast_one_is_not() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("a.epub"), b"x").unwrap();
        let lib = library(dir.path());
        assert_eq!(lib.snapshot().await.books.len(), 1);
        // A quick scan (a local disk): every request sees what is there now
        std::fs::write(dir.path().join("b.epub"), b"x").unwrap();
        assert_eq!(lib.snapshot().await.books.len(), 2);
        // A scan that took seconds (a share): requests right after it do not start another one
        *lib.last_scan.lock().unwrap() = Some((std::time::Instant::now(), std::time::Duration::from_secs(5)));
        std::fs::write(dir.path().join("c.epub"), b"x").unwrap();
        assert_eq!(lib.snapshot().await.books.len(), 2);
        // Unless something was changed in the panel meanwhile
        lib.invalidate();
        assert_eq!(lib.snapshot().await.books.len(), 3);
        // Requests that were waiting while a scan ran take its result: here, with the scan lock held
        // by someone else, two of them wait, a scan is finished, and neither starts another
        let guard = lib.scan_lock.lock().await;
        let seen = lib.scans.load(Ordering::SeqCst);
        let waiting: Vec<_> = (0..2)
            .map(|_| {
                let lib = lib.clone();
                tokio::spawn(async move { lib.refresh().await })
            })
            .collect();
        tokio::task::yield_now().await;
        lib.scans.fetch_add(1, Ordering::SeqCst);
        drop(guard);
        for task in waiting {
            assert_eq!(task.await.unwrap().books.len(), 3);
        }
        assert_eq!(lib.scans.load(Ordering::SeqCst), seen + 1, "nobody scanned again");
    }

    #[tokio::test]
    async fn book_lookup_is_confined() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("a.epub"), b"x").unwrap();
        std::fs::write(dir.path().join("a.mp3"), b"x").unwrap();
        let lib = library(&dir.path().join("."));
        assert!(lib.book("a.epub").await.is_some());
        assert!(lib.book("a.mp3").await.is_none());
        assert!(lib.book("../a.epub").await.is_none());
        assert!(lib.book("missing.epub").await.is_none());
    }

    #[test]
    fn sort_modes() {
        let book = |title: &str, secs: i64| Book {
            path: title.into(),
            folder: String::new(),
            file_name: title.into(),
            title: title.into(),
            authors: vec![],
            size: 0,
            modified: DateTime::from_timestamp(secs, 0).unwrap(),
            mime: String::new(),
            format: String::new(),
            has_cover: false,
            readable: false,
            edited: false,
            article: false,
            meta: BookMeta::default(),
        };
        let mut books = vec![book("b 10", 1), book("B 2", 3), book("a", 2)];
        let titles = |b: &[Book]| b.iter().map(|b| b.title.clone()).collect::<Vec<_>>();
        SortMode::NameAsc.sort(&mut books);
        assert_eq!(titles(&books), ["a", "B 2", "b 10"]);
        SortMode::DateDesc.sort(&mut books);
        assert_eq!(titles(&books), ["B 2", "a", "b 10"]);
        SortMode::parse(Some("date-asc")).sort(&mut books);
        assert_eq!(titles(&books), ["b 10", "a", "B 2"]);
        assert_eq!(SortMode::parse(Some("bogus")), SortMode::DateDesc);

        // A series sorts under its name and in volume order, whatever the titles say
        let in_series = |title: &str, series: &str, index: Option<&str>| {
            let mut b = book(title, 0);
            b.meta.series = Some(series.into());
            b.meta.series_index = index.map(str::to_string);
            b
        };
        let mut books = vec![
            in_series("Zeta", "Mistborn", Some("2")),
            book("Neuromancer", 0),
            in_series("Alpha", "Mistborn", Some("10")),
            in_series("Beta", "Mistborn", None),
            in_series("Gamma", "Mistborn", Some("1.5")),
            book("Anathem", 0),
        ];
        SortMode::NameAsc.sort(&mut books);
        assert_eq!(
            titles(&books),
            ["Anathem", "Gamma", "Zeta", "Alpha", "Beta", "Neuromancer"]
        );
    }

    #[test]
    fn sizes() {
        assert_eq!(format_size(512), "512 B");
        assert_eq!(format_size(1536), "1.5 KB");
        assert_eq!(format_size(124_928), "122 KB");
        assert_eq!(format_size(4_928_307), "4.7 MB");
    }
}
