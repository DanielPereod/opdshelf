//! Articles saved from a web address. The page is downloaded, its readable part kept (what
//! a browser's reader view shows: the text and its pictures, without menus, ads or
//! comments) and saved as an EPUB in the articles folder of BOOKS_DIR. From there the web
//! reader, the OPDS catalog, KOReader and the apps open it like any other book, and
//! reading positions and highlights sync the same way.

mod destination;
#[cfg(test)]
mod import_tests;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use dom_smoothie::dom_query::{Document, NodeRef};
use reqwest::Url;
use serde::Deserialize;
use serde_json::json;
use std::fmt::Write as _;
use std::io::Write as _;
use std::time::Duration;

use crate::opds::escape;
use crate::web::{api_error, AppState};

/// The largest page read, and the largest picture kept.
const MAX_PAGE: usize = 10 * 1024 * 1024;
const MAX_IMAGE: usize = 10 * 1024 * 1024;
/// Pictures past this many are left out, so a long gallery does not make a huge book.
const MAX_IMAGES: usize = 60;
/// Pictures wider or taller than this are made smaller: e-readers have small screens.
const MAX_SIDE: u32 = 1600;
/// Some sites only answer browsers.
const USER_AGENT: &str =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 OPDShelf";

/// Marks where a picture goes in the text, until it is downloaded. Private use characters,
/// which are taken out of the page's own text.
const IMAGE_START: char = '\u{E000}';
const IMAGE_END: char = '\u{E001}';

#[derive(Debug, PartialEq, Eq)]
pub enum ImportError {
    InvalidUrl,
    Fetch,
    NotHtml,
    NoArticle,
    Save,
}

impl ImportError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::InvalidUrl => "invalid_url",
            Self::Fetch => "fetch",
            Self::NotHtml => "not_html",
            Self::NoArticle => "no_article",
            Self::Save => "save",
        }
    }

    /// What went wrong, in words the panel translates.
    pub fn message(&self) -> &'static str {
        match self {
            Self::InvalidUrl => "That is not a web address",
            Self::Fetch => "The page could not be downloaded. Check the address, or try again later.",
            Self::NotHtml => "That address is not a web page",
            Self::NoArticle => "No article was found on that page",
            Self::Save => "The article could not be saved",
        }
    }

    fn status(&self) -> StatusCode {
        match self {
            Self::InvalidUrl => StatusCode::BAD_REQUEST,
            Self::Fetch => StatusCode::BAD_GATEWAY,
            Self::NotHtml => StatusCode::UNSUPPORTED_MEDIA_TYPE,
            Self::NoArticle => StatusCode::UNPROCESSABLE_ENTITY,
            Self::Save => StatusCode::INTERNAL_SERVER_ERROR,
        }
    }
}

/// The first web address in a text. Apps share a page as text, often as its title and then
/// its address; a bare `example.com/page` counts too.
pub fn find_url(text: &str) -> Option<Url> {
    let trim = |word: &str| {
        word.trim_start_matches(['<', '(', '[', '"', '\'', '«', '“'])
            .trim_end_matches(['>', ')', ']', '"', '\'', '»', '”', '.', ',', ';', ':', '!', '?'])
            .to_string()
    };
    let words: Vec<String> = text.split_whitespace().map(trim).collect();
    let parse = |candidate: &str| {
        Url::parse(candidate)
            .ok()
            .filter(|u| matches!(u.scheme(), "http" | "https") && u.host_str().is_some_and(|h| !h.is_empty()))
    };
    if let Some(url) = words
        .iter()
        .filter(|w| w.starts_with("http://") || w.starts_with("https://"))
        .find_map(|w| parse(w))
    {
        return Some(url);
    }
    // Only the whole text as a bare address: a word with a dot in a sentence is not one
    match words.as_slice() {
        [word] if word.contains('.') && !word.contains('@') && !word.contains("://") => {
            parse(&format!("https://{word}"))
        }
        _ => None,
    }
}

/// Reads a text in the page's own encoding: the one the server names, else the one the
/// page declares in its first bytes, else UTF-8.
fn decode(bytes: &[u8], content_type: Option<&str>) -> String {
    let label = |text: &str| -> Option<&'static encoding_rs::Encoding> {
        let lower = text.to_ascii_lowercase();
        let at = lower.find("charset")?;
        let rest = lower[at + 7..].trim_start().strip_prefix('=')?.trim_start();
        let value: String = rest
            .trim_start_matches(['"', '\''])
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | ':' | '.'))
            .collect();
        encoding_rs::Encoding::for_label(value.as_bytes())
    };
    let head = String::from_utf8_lossy(&bytes[..bytes.len().min(4096)]);
    let encoding = encoding_rs::Encoding::for_bom(bytes)
        .map(|(e, _)| e)
        .or_else(|| content_type.and_then(label))
        .or_else(|| label(&head))
        .unwrap_or(encoding_rs::UTF_8);
    encoding.decode(bytes).0.into_owned()
}

fn client() -> Result<reqwest::Client, reqwest::Error> {
    let builder = reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .connect_timeout(Duration::from_secs(10))
        .no_proxy()
        .dns_resolver(std::sync::Arc::new(destination::PublicResolver))
        .redirect(reqwest::redirect::Policy::none());
    #[cfg(test)]
    let builder = builder.resolve("article.test", ([127, 0, 0, 1], 0).into());
    builder.build()
}

/// Reparse and check the URL actually sent at every hop, including relative redirects.
async fn request(client: &reqwest::Client, mut url: Url) -> Result<reqwest::Response, String> {
    const MAX_REDIRECTS: usize = 10;
    for _ in 0..=MAX_REDIRECTS {
        if !destination::allowed(&url) {
            return Err("Destination unavailable".into());
        }
        let response = client
            .get(url.clone())
            .header(reqwest::header::ACCEPT_LANGUAGE, "*")
            .send()
            .await
            .map_err(|error| error.without_url().to_string())?;
        if !matches!(response.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            return Ok(response);
        }
        let location = response
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|value| value.to_str().ok())
            .ok_or("Missing redirect location")?;
        url = url.join(location).map_err(|error| error.to_string())?;
    }
    Err("Too many redirects".into())
}

/// The timeout covers DNS, all redirects and the response body together.
async fn fetch(client: &reqwest::Client, url: &Url, limit: usize) -> Result<(Url, Option<String>, Vec<u8>), String> {
    tokio::time::timeout(Duration::from_secs(30), download(client, url, limit))
        .await
        .map_err(|error| error.to_string())?
}

/// Downloads up to `limit` bytes, with the content type and final address.
async fn download(client: &reqwest::Client, url: &Url, limit: usize) -> Result<(Url, Option<String>, Vec<u8>), String> {
    let mut response = request(client, url.clone()).await?;
    if !response.status().is_success() {
        return Err(format!("status {}", response.status()));
    }
    if response.content_length().is_some_and(|n| n > limit as u64) {
        return Err("too large".into());
    }
    let final_url = response.url().clone();
    let content_type = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    let mut body = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|error| error.without_url().to_string())?
    {
        body.extend_from_slice(&chunk);
        if body.len() > limit {
            return Err("too large".into());
        }
    }
    Ok((final_url, content_type, body))
}

/// The readable part of a page, with where its pictures go.
#[derive(Debug, Default)]
pub struct Article {
    pub title: String,
    pub byline: Option<String>,
    pub site: Option<String>,
    pub published: Option<String>,
    pub language: Option<String>,
    pub excerpt: Option<String>,
    /// The page's own picture for it (`og:image`), used as the cover.
    pub lead_image: Option<Url>,
    /// XHTML, with a mark for each picture (its number in `images`).
    pub body: String,
    pub images: Vec<Url>,
}

/// Picks the readable part of `html`, as a browser's reader view does.
pub fn extract(html: &str, url: &Url) -> Result<Article, ImportError> {
    let mut readability = dom_smoothie::Readability::new(html, Some(url.as_str()), None).map_err(|err| {
        tracing::debug!("article of {url}: {err}");
        ImportError::NoArticle
    })?;
    let found = readability.parse().map_err(|err| {
        tracing::debug!("article of {url}: {err}");
        ImportError::NoArticle
    })?;
    let clean = |text: Option<String>| {
        text.map(|t| t.split_whitespace().collect::<Vec<_>>().join(" "))
            .filter(|t| !t.is_empty())
    };
    let site = clean(found.site_name.clone());
    let title = clean(Some(found.title.clone()))
        .map(|t| without_site(&t, site.as_deref()))
        .or_else(|| site.clone())
        .unwrap_or_else(|| url.host_str().unwrap_or("Article").to_string());

    let mut writer = Writer {
        out: String::new(),
        images: Vec::new(),
        base: url.clone(),
        title: title.to_lowercase(),
        skipped_title: false,
    };
    let content = Document::from(found.content.as_ref());
    for node in content.select("body").nodes() {
        for child in node.children() {
            writer.node(&child);
        }
    }
    if found.text_content.trim().is_empty() && writer.images.is_empty() {
        return Err(ImportError::NoArticle);
    }
    let language = found
        .lang
        .as_deref()
        .map(|l| l.trim().replace('_', "-"))
        .filter(|l| !l.is_empty() && l.len() <= 35 && l.chars().all(|c| c.is_ascii_alphanumeric() || c == '-'));
    Ok(Article {
        title,
        byline: clean(found.byline.clone()),
        site,
        published: found
            .published_time
            .as_deref()
            .map(str::trim)
            .filter(|d| crate::metadata::plausible_date(d))
            .map(str::to_string),
        language,
        excerpt: clean(found.excerpt.clone()),
        lead_image: found
            .image
            .as_deref()
            .and_then(|i| url.join(i).ok())
            .filter(|u| matches!(u.scheme(), "http" | "https")),
        body: writer.out,
        images: writer.images,
    })
}

/// A page's title without the site's name, as in "Title | Site" or "Site - Title".
fn without_site(title: &str, site: Option<&str>) -> String {
    let Some(site) = site.filter(|s| !s.is_empty() && *s != title) else {
        return title.to_string();
    };
    for separator in [" | ", " - ", " – ", " — ", " · ", " :: ", " » ", ": "] {
        let trimmed = title
            .strip_suffix(&format!("{separator}{site}"))
            .or_else(|| title.strip_prefix(&format!("{site}{separator}")));
        if let Some(trimmed) = trimmed.map(str::trim).filter(|t| !t.is_empty()) {
            return trimmed.to_string();
        }
    }
    title.to_string()
}

/// Writes the article's HTML as XHTML, keeping only what a book needs.
struct Writer {
    out: String,
    images: Vec<Url>,
    base: Url,
    /// The article's title, lower case: a heading that repeats it at the top is left out.
    title: String,
    skipped_title: bool,
}

/// Elements dropped with everything inside them.
const DROPPED: &[&str] = &[
    "script", "style", "noscript", "iframe", "object", "embed", "svg", "math", "canvas", "video", "audio", "form",
    "button", "input", "select", "textarea", "template", "nav", "source", "track", "map", "dialog", "head", "link",
    "meta", "title",
];
/// Elements kept as they are.
const KEPT: &[&str] = &[
    "p",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "blockquote",
    "pre",
    "code",
    "ul",
    "ol",
    "li",
    "dl",
    "dt",
    "dd",
    "table",
    "thead",
    "tbody",
    "tfoot",
    "tr",
    "th",
    "td",
    "caption",
    "figure",
    "figcaption",
    "a",
    "em",
    "i",
    "strong",
    "b",
    "u",
    "s",
    "sub",
    "sup",
    "small",
    "span",
    "mark",
    "cite",
    "q",
    "abbr",
    "del",
    "ins",
    "kbd",
    "samp",
    "var",
    "time",
    "div",
];
/// Sections of a page, kept as a plain block.
const BLOCKS: &[&str] = &[
    "section", "article", "main", "header", "footer", "aside", "details", "summary",
];

impl Writer {
    fn text(&mut self, text: &str) {
        for c in escape(text).chars() {
            if c != IMAGE_START && c != IMAGE_END {
                self.out.push(c);
            }
        }
    }

    fn children(&mut self, node: &NodeRef) {
        for child in node.children() {
            self.node(&child);
        }
    }

    fn node(&mut self, node: &NodeRef) {
        if node.is_text() {
            self.text(&node.text());
            return;
        }
        let Some(name) = node.node_name() else { return };
        let name = name.to_ascii_lowercase();
        if DROPPED.contains(&name.as_str()) {
            return;
        }
        match name.as_str() {
            "br" => self.out.push_str("<br/>"),
            "hr" => self.out.push_str("<hr/>"),
            "img" => self.image(node),
            "picture" => {
                // Its <img>; the <source>s are left out
                for child in node.children() {
                    self.node(&child);
                }
            }
            "h1" | "h2" | "h3" if !self.skipped_title && self.out.trim().is_empty() => {
                // The page's own title at the top is already in the book's heading
                let text = node
                    .text()
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ")
                    .to_lowercase();
                if text == self.title {
                    self.skipped_title = true;
                } else {
                    self.element(node, &name);
                }
            }
            n if KEPT.contains(&n) => self.element(node, n),
            n if BLOCKS.contains(&n) => self.element(node, "div"),
            // Anything else keeps its content
            _ => self.children(node),
        }
    }

    fn element(&mut self, node: &NodeRef, name: &str) {
        let mut attrs = String::new();
        let attr = |key: &str| node.attr(key).map(|v| v.to_string()).filter(|v| !v.trim().is_empty());
        match name {
            "a" => {
                // Links to other pages stay; links inside the page and scripts do not
                let href = attr("href")
                    .filter(|h| !h.starts_with('#'))
                    .and_then(|h| self.base.join(h.trim()).ok())
                    .filter(|u| matches!(u.scheme(), "http" | "https" | "mailto"));
                match href {
                    Some(href) => {
                        let _ = write!(attrs, r#" href="{}""#, escape(href.as_str()));
                    }
                    None => return self.children(node),
                }
            }
            "td" | "th" => {
                for key in ["colspan", "rowspan"] {
                    if let Some(n) = attr(key).and_then(|v| v.trim().parse::<u16>().ok()) {
                        let _ = write!(attrs, r#" {key}="{n}""#);
                    }
                }
            }
            "ol" => {
                if let Some(n) = attr("start").and_then(|v| v.trim().parse::<i32>().ok()) {
                    let _ = write!(attrs, r#" start="{n}""#);
                }
            }
            "abbr" => {
                if let Some(title) = attr("title") {
                    let _ = write!(attrs, r#" title="{}""#, escape(&title));
                }
            }
            _ => {}
        }
        if let Some(lang) =
            attr("lang").filter(|l| l.len() <= 35 && l.chars().all(|c| c.is_ascii_alphanumeric() || c == '-'))
        {
            let _ = write!(attrs, r#" xml:lang="{lang}""#);
        }
        let _ = write!(self.out, "<{name}{attrs}>");
        self.children(node);
        let _ = write!(self.out, "</{name}>");
    }

    fn image(&mut self, node: &NodeRef) {
        let src = node
            .attr("src")
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty() && !s.trim_start().starts_with("data:"))
            .or_else(|| largest_in_srcset(&node.attr("srcset").unwrap_or_default()));
        let Some(url) = src
            .and_then(|s| self.base.join(s.trim()).ok())
            .filter(|u| matches!(u.scheme(), "http" | "https"))
        else {
            return;
        };
        let index = match self.images.iter().position(|u| *u == url) {
            Some(i) => i,
            None if self.images.len() < MAX_IMAGES => {
                self.images.push(url);
                self.images.len() - 1
            }
            None => return,
        };
        let alt = node.attr("alt").map(|a| a.to_string()).unwrap_or_default();
        let _ = write!(self.out, "{IMAGE_START}{index}|");
        self.text(&alt);
        self.out.push(IMAGE_END);
    }
}

/// The widest picture of a `srcset`, up to the size kept.
fn largest_in_srcset(srcset: &str) -> Option<String> {
    let candidates: Vec<(String, u32)> = srcset
        .split(',')
        .filter_map(|part| {
            let mut pieces = part.split_whitespace();
            let url = pieces.next()?.to_string();
            let width = pieces
                .next()
                .and_then(|w| w.strip_suffix('w'))
                .and_then(|w| w.parse().ok())
                .unwrap_or(0);
            Some((url, width))
        })
        .filter(|(url, _)| !url.starts_with("data:"))
        .collect();
    candidates
        .iter()
        .filter(|(_, w)| *w <= MAX_SIDE)
        .max_by_key(|(_, w)| *w)
        .or_else(|| candidates.iter().min_by_key(|(_, w)| *w))
        .map(|(url, _)| url.clone())
}

/// A picture ready for the book.
#[derive(Clone, Debug)]
pub struct Picture {
    pub data: Vec<u8>,
    pub extension: &'static str,
    pub mime: &'static str,
}

/// JPEG, PNG and GIF go in as they are, or smaller if they are large; WebP and the rest
/// become JPEG or PNG, which every e-reader shows. Tiny ones (tracking pixels) are left out.
pub fn prepare_picture(bytes: &[u8]) -> Option<Picture> {
    use image::ImageFormat;
    let format = image::guess_format(bytes).ok()?;
    let reader = image::ImageReader::with_format(std::io::Cursor::new(bytes), format);
    let (width, height) = reader.into_dimensions().ok()?;
    if width < 8 || height < 8 {
        return None;
    }
    let small = width <= MAX_SIDE && height <= MAX_SIDE;
    match format {
        ImageFormat::Jpeg if small => {
            return Some(Picture {
                data: bytes.to_vec(),
                extension: "jpg",
                mime: "image/jpeg",
            });
        }
        ImageFormat::Png if small => {
            return Some(Picture {
                data: bytes.to_vec(),
                extension: "png",
                mime: "image/png",
            });
        }
        // Animated GIFs would stop moving if they were made smaller
        ImageFormat::Gif => {
            return Some(Picture {
                data: bytes.to_vec(),
                extension: "gif",
                mime: "image/gif",
            })
        }
        _ => {}
    }
    let mut picture = image::load_from_memory_with_format(bytes, format).ok()?;
    if !small {
        picture = picture.resize(MAX_SIDE, MAX_SIDE, image::imageops::FilterType::Triangle);
    }
    let mut data = Vec::new();
    if picture.color().has_alpha() {
        picture
            .write_to(&mut std::io::Cursor::new(&mut data), ImageFormat::Png)
            .ok()?;
        Some(Picture {
            data,
            extension: "png",
            mime: "image/png",
        })
    } else {
        let rgb = picture.to_rgb8();
        image::codecs::jpeg::JpegEncoder::new_with_quality(&mut data, 85)
            .encode_image(&rgb)
            .ok()?;
        Some(Picture {
            data,
            extension: "jpg",
            mime: "image/jpeg",
        })
    }
}

async fn download_pictures(client: &reqwest::Client, urls: &[Url]) -> Vec<Option<Picture>> {
    use futures_util::StreamExt;
    futures_util::stream::iter(urls.iter().cloned())
        .map(|url| async move {
            let (_, _, bytes) = fetch(client, &url, MAX_IMAGE)
                .await
                .map_err(|err| tracing::debug!("cannot download picture: {err}"))
                .ok()?;
            tokio::task::spawn_blocking(move || prepare_picture(&bytes))
                .await
                .ok()
                .flatten()
        })
        .buffered(4)
        .collect()
        .await
}

const CSS: &str = "body { margin: 0 4%; line-height: 1.5; }
h1 { font-size: 1.6em; line-height: 1.25; margin: 0.5em 0 0.3em; }
h2 { font-size: 1.3em; } h3 { font-size: 1.15em; } h4, h5, h6 { font-size: 1em; }
.meta { color: #555; font-size: 0.9em; margin: 0 0 0.3em; text-indent: 0; }
.source { font-size: 0.8em; margin: 0 0 1.5em; text-indent: 0; word-break: break-all; }
img { max-width: 100%; height: auto; display: block; margin: 1em auto; }
figure { margin: 1em 0; } figcaption { font-size: 0.85em; color: #555; text-align: center; }
blockquote { margin: 1em 1.5em; font-style: italic; }
pre { white-space: pre-wrap; font-size: 0.85em; }
table { border-collapse: collapse; } td, th { border: 1px solid #999; padding: 0.2em 0.4em; }
";

/// The EPUB of an article: one chapter with a heading (title, author, site, date and the
/// address it came from), its text and its pictures. `pictures` follows `article.images`.
pub fn build_epub(
    article: &Article,
    source: &Url,
    pictures: &[Option<Picture>],
    cover: Option<&Picture>,
) -> std::io::Result<Vec<u8>> {
    use zip::write::SimpleFileOptions;
    let mut names: Vec<Option<String>> = Vec::with_capacity(pictures.len());
    for (i, picture) in pictures.iter().enumerate() {
        names.push(picture.as_ref().map(|p| format!("images/{}.{}", i + 1, p.extension)));
    }
    // The marks become pictures, or nothing when one could not be downloaded
    let mut body = String::with_capacity(article.body.len());
    let mut rest = article.body.as_str();
    while let Some(start) = rest.find(IMAGE_START) {
        body.push_str(&rest[..start]);
        let after = &rest[start + IMAGE_START.len_utf8()..];
        let end = after.find(IMAGE_END).unwrap_or(after.len());
        let (index, alt) = after[..end].split_once('|').unwrap_or(("", ""));
        if let Some(name) = index
            .parse::<usize>()
            .ok()
            .and_then(|i| names.get(i))
            .and_then(|n| n.as_ref())
        {
            let _ = write!(body, r#"<img src="{name}" alt="{alt}"/>"#);
        }
        rest = after.get(end + IMAGE_END.len_utf8()..).unwrap_or("");
    }
    body.push_str(rest);

    let language = article.language.clone().unwrap_or_else(|| "en".into());
    let title = escape(&article.title);
    let mut meta_line = Vec::new();
    if let Some(byline) = &article.byline {
        meta_line.push(escape(byline));
    }
    if let Some(site) = article.site.as_ref().filter(|s| Some(*s) != article.byline.as_ref()) {
        meta_line.push(escape(site));
    }
    if let Some(date) = &article.published {
        meta_line.push(escape(date.get(..10).unwrap_or(date)));
    }
    let mut chapter = String::new();
    let _ = write!(
        chapter,
        r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="{lang}" lang="{lang}">
<head><meta charset="UTF-8"/><title>{title}</title><link rel="stylesheet" type="text/css" href="style.css"/></head>
<body>
<h1>{title}</h1>
"#,
        lang = escape(&language),
    );
    if !meta_line.is_empty() {
        let _ = writeln!(chapter, r#"<p class="meta">{}</p>"#, meta_line.join(" · "));
    }
    let _ = writeln!(
        chapter,
        r#"<p class="source"><a href="{0}">{0}</a></p>"#,
        escape(source.as_str())
    );
    chapter.push_str(&body);
    chapter.push_str("\n</body>\n</html>\n");

    // The page's address is the book's identifier: the same page is not saved twice
    let id = source.as_str();
    let modified = chrono::Utc::now().format("%Y-%m-%dT%H:%M:%SZ");
    let mut manifest = String::new();
    let mut opf_meta = String::new();
    for (name, picture) in names.iter().zip(pictures) {
        if let (Some(name), Some(picture)) = (name, picture) {
            let _ = write!(
                manifest,
                r#"<item id="{}" href="{name}" media-type="{}"/>"#,
                name.replace(['/', '.'], "-"),
                picture.mime
            );
        }
    }
    if let Some(cover) = cover {
        let _ = write!(
            manifest,
            r#"<item id="cover" href="images/cover.{}" media-type="{}" properties="cover-image"/>"#,
            cover.extension, cover.mime
        );
        opf_meta.push_str(r#"<meta name="cover" content="cover"/>"#);
    }
    let mut dc = String::new();
    let _ = write!(dc, "<dc:identifier id=\"uid\">{}</dc:identifier>", escape(id));
    let _ = write!(dc, "<dc:source>{}</dc:source>", escape(source.as_str()));
    let _ = write!(dc, "<dc:title>{title}</dc:title>");
    let _ = write!(dc, "<dc:language>{}</dc:language>", escape(&language));
    if let Some(author) = article.byline.as_ref().or(article.site.as_ref()) {
        let _ = write!(dc, "<dc:creator>{}</dc:creator>", escape(author));
    }
    if let Some(site) = &article.site {
        let _ = write!(dc, "<dc:publisher>{}</dc:publisher>", escape(site));
    }
    if let Some(date) = &article.published {
        let _ = write!(dc, "<dc:date>{}</dc:date>", escape(date));
    }
    if let Some(excerpt) = &article.excerpt {
        let _ = write!(dc, "<dc:description>{}</dc:description>", escape(excerpt));
    }
    let opf = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">{dc}<meta property="dcterms:modified">{modified}</meta>{opf_meta}</metadata>
<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="style" href="style.css" media-type="text/css"/><item id="article" href="article.xhtml" media-type="application/xhtml+xml"/>{manifest}</manifest>
<spine toc="ncx"><itemref idref="article"/></spine>
</package>
"#
    );
    let nav = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><meta charset="UTF-8"/><title>{title}</title></head>
<body><nav epub:type="toc"><ol><li><a href="article.xhtml">{title}</a></li></ol></nav></body></html>
"#
    );
    let ncx = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="{}"/></head>
<docTitle><text>{title}</text></docTitle>
<navMap><navPoint id="article" playOrder="1"><navLabel><text>{title}</text></navLabel><content src="article.xhtml"/></navPoint></navMap></ncx>
"#,
        escape(id)
    );

    let mut zip = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
    let stored = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored);
    let deflated = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    zip.start_file("mimetype", stored)?;
    zip.write_all(b"application/epub+zip")?;
    zip.start_file("META-INF/container.xml", deflated)?;
    zip.write_all(br#"<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>
"#)?;
    for (name, text) in [
        ("OEBPS/content.opf", opf.as_str()),
        ("OEBPS/nav.xhtml", nav.as_str()),
        ("OEBPS/toc.ncx", ncx.as_str()),
        ("OEBPS/style.css", CSS),
        ("OEBPS/article.xhtml", chapter.as_str()),
    ] {
        zip.start_file(name, deflated)?;
        zip.write_all(text.as_bytes())?;
    }
    for (name, picture) in names.iter().zip(pictures) {
        if let (Some(name), Some(picture)) = (name, picture) {
            // Pictures are compressed already
            zip.start_file(format!("OEBPS/{name}"), stored)?;
            zip.write_all(&picture.data)?;
        }
    }
    if let Some(cover) = cover {
        zip.start_file(format!("OEBPS/images/cover.{}", cover.extension), stored)?;
        zip.write_all(&cover.data)?;
    }
    Ok(zip.finish()?.into_inner())
}

/// A file name for an article: its title, without the characters file systems refuse.
pub fn file_name(title: &str) -> String {
    let mut name: String = title
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => ' ',
            c if c.is_control() => ' ',
            c => c,
        })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if name.chars().count() > 100 {
        name = name.chars().take(100).collect::<String>().trim_end().to_string();
    }
    let name = name.trim_matches(['.', ' ']).to_string();
    let name = if name.is_empty() { "Article".to_string() } else { name };
    format!("{name}.epub")
}

/// An article saved, or found already saved.
pub struct Saved {
    pub path: String,
    pub title: String,
    pub existing: bool,
}

/// Downloads the page at `address`, keeps its article and saves it as an EPUB in the
/// articles folder. A page saved before is not saved twice.
pub async fn import(state: &AppState, address: &str) -> Result<Saved, ImportError> {
    let url = find_url(address).ok_or(ImportError::InvalidUrl)?;
    let folder = state.library.articles_folder().unwrap_or("Articles").to_string();
    let saved_before = |snapshot: &crate::library::Snapshot, url: &Url| {
        snapshot
            .articles()
            .into_iter()
            .find(|b| b.meta.identifier.as_deref() == Some(url.as_str()))
            .map(|b| Saved {
                path: b.path.clone(),
                title: b.title.clone(),
                existing: true,
            })
    };
    if let Some(saved) = saved_before(&*state.library.snapshot().await, &url) {
        return Ok(saved);
    }

    let client = client().map_err(|_| ImportError::Fetch)?;
    let (final_url, content_type, bytes) = fetch(&client, &url, MAX_PAGE).await.map_err(|err| {
        tracing::info!("cannot download article: {err}");
        ImportError::Fetch
    })?;
    let is_html = content_type.as_deref().is_none_or(|t| {
        let t = t.to_ascii_lowercase();
        t.contains("html") || t.contains("xml")
    });
    if !is_html {
        return Err(ImportError::NotHtml);
    }
    if final_url != url {
        if let Some(saved) = saved_before(&*state.library.snapshot().await, &final_url) {
            return Ok(saved);
        }
    }
    let html = decode(&bytes, content_type.as_deref());
    let page_url = final_url.clone();
    let article = tokio::task::spawn_blocking(move || extract(&html, &page_url))
        .await
        .map_err(|_| ImportError::NoArticle)??;

    let pictures = download_pictures(&client, &article.images).await;
    // The page's own picture for the article, or else its first one, is the cover
    let cover = match &article.lead_image {
        Some(lead) => match article.images.iter().position(|u| u == lead) {
            Some(i) => pictures[i].clone(),
            None => download_pictures(&client, std::slice::from_ref(lead))
                .await
                .pop()
                .flatten(),
        },
        None => None,
    }
    .or_else(|| pictures.iter().flatten().next().cloned());

    let title = article.title.clone();
    let epub = tokio::task::spawn_blocking(move || build_epub(&article, &final_url, &pictures, cover.as_ref()))
        .await
        .map_err(|_| ImportError::Save)?
        .map_err(|err| {
            tracing::warn!("cannot build the EPUB of {url}: {err}");
            ImportError::Save
        })?;
    let body = futures_util::stream::once(async move { Ok(axum::body::Bytes::from(epub)) });
    let path = crate::web::save_book(state, &folder, &file_name(&title), body)
        .await
        .map_err(|err| {
            tracing::warn!("cannot save the article of {url}: {err}");
            ImportError::Save
        })?;
    tracing::info!("saved the article {url} as {path}");
    Ok(Saved {
        path,
        title,
        existing: false,
    })
}

#[derive(Deserialize)]
pub struct ImportRequest {
    /// A web address, or a text with one (as apps share pages).
    url: String,
}

/// `POST /api/articles` with `{"url": "…"}`: saves the article and answers its path and
/// title, and whether it had been saved before.
pub async fn api_import(State(state): State<AppState>, Json(request): Json<ImportRequest>) -> Response {
    match import(&state, &request.url).await {
        Ok(saved) => {
            let status = if saved.existing {
                StatusCode::OK
            } else {
                StatusCode::CREATED
            };
            (
                status,
                Json(json!({ "path": saved.path, "title": saved.title, "existing": saved.existing })),
            )
                .into_response()
        }
        Err(err) => api_error(err.status(), err.code(), err.message()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse_xml(text: &str) -> Result<roxmltree::Document<'_>, roxmltree::Error> {
        let options = roxmltree::ParsingOptions {
            allow_dtd: true,
            ..Default::default()
        };
        roxmltree::Document::parse_with_options(text, options)
    }

    #[test]
    fn finds_the_address_in_a_shared_text() {
        let url = |t: &str| find_url(t).map(|u| u.to_string());
        assert_eq!(
            url("https://example.com/a?b=1").as_deref(),
            Some("https://example.com/a?b=1")
        );
        assert_eq!(
            url("Una lectura (https://example.com/post/1).").as_deref(),
            Some("https://example.com/post/1")
        );
        assert_eq!(url("Title\nhttp://x.org/p").as_deref(), Some("http://x.org/p"));
        assert_eq!(url("example.com/page").as_deref(), Some("https://example.com/page"));
        assert_eq!(url("just some words."), None);
        assert_eq!(url("see example.com later"), None);
        assert_eq!(url("ftp://example.com/file"), None);
        assert_eq!(url("javascript:alert(1)"), None);
        assert_eq!(url("me@example.com"), None);
    }

    #[test]
    fn reads_the_page_in_its_encoding() {
        let latin1 = b"<html><head><meta charset=\"iso-8859-1\"></head><body>Espa\xf1a</body></html>";
        assert!(decode(latin1, None).contains("España"));
        assert!(decode(latin1, Some("text/html; charset=windows-1252")).contains("España"));
        assert!(decode("ñ".as_bytes(), Some("text/html")).contains('ñ'));
    }

    #[test]
    fn picks_a_picture_of_a_srcset() {
        assert_eq!(
            largest_in_srcset("a.jpg 320w, b.jpg 1024w, c.jpg 4000w").as_deref(),
            Some("b.jpg")
        );
        assert_eq!(
            largest_in_srcset("huge.jpg 5000w, bigger.jpg 8000w").as_deref(),
            Some("huge.jpg")
        );
        assert_eq!(largest_in_srcset("x.jpg 2x").as_deref(), Some("x.jpg"));
        assert_eq!(largest_in_srcset(""), None);
    }

    #[test]
    fn the_title_leaves_out_the_site() {
        assert_eq!(without_site("Hola | El Blog", Some("El Blog")), "Hola");
        assert_eq!(without_site("El Blog - Hola", Some("El Blog")), "Hola");
        assert_eq!(without_site("Hola - mundo", Some("El Blog")), "Hola - mundo");
        assert_eq!(without_site("El Blog", Some("El Blog")), "El Blog");
        assert_eq!(without_site("Hola", None), "Hola");
    }

    #[test]
    fn names_files_after_the_title() {
        assert_eq!(file_name("What is: a/b?"), "What is a b.epub");
        assert_eq!(file_name("..."), "Article.epub");
        assert_eq!(file_name(&"x".repeat(300)).chars().count(), 105);
    }

    const PAGE: &str = r#"<!DOCTYPE html><html lang="es"><head><title>Cómo leer más | El Blog</title>
<meta property="og:site_name" content="El Blog"><meta name="author" content="Ana Pérez">
<meta property="og:image" content="/lead.jpg"></head>
<body><nav><a href="/">Inicio</a> <a href="/about">Sobre</a></nav>
<div class="ads">Compra ya</div>
<article><h1>Cómo leer más</h1>
<p>Leer un poco cada día es la forma más sencilla de leer más. <a href="/otra">Otra entrada</a> y <a href="javascript:x()">nada</a>.</p>
<p>Un párrafo largo con bastante texto para que el extractor lo considere el contenido principal de la página, con comas, frases y más frases, porque así funciona la legibilidad.</p>
<figure><img src="foto.png" alt="Una foto &amp; más"><figcaption>Pie de foto</figcaption></figure>
<p>Otro párrafo largo con bastante texto, que habla de libros, de bibliotecas, de lectores electrónicos y de cómo guardar artículos para leerlos después.</p>
<script>alert(1)</script>
</article>
<footer>© 2026 El Blog · Aviso legal · Cookies</footer></body></html>"#;

    #[test]
    fn keeps_the_article_and_drops_the_rest() {
        let url = Url::parse("https://blog.example/posts/leer").unwrap();
        let article = extract(PAGE, &url).unwrap();
        assert_eq!(article.title, "Cómo leer más");
        assert_eq!(article.byline.as_deref(), Some("Ana Pérez"));
        assert_eq!(article.site.as_deref(), Some("El Blog"));
        assert_eq!(article.language.as_deref(), Some("es"));
        assert_eq!(
            article.lead_image.as_ref().map(Url::as_str),
            Some("https://blog.example/lead.jpg")
        );
        assert_eq!(
            article.images,
            vec![Url::parse("https://blog.example/posts/foto.png").unwrap()]
        );
        let body = &article.body;
        assert!(body.contains("Leer un poco cada día"), "{body}");
        assert!(
            body.contains(r#"<a href="https://blog.example/otra">Otra entrada</a>"#),
            "{body}"
        );
        assert!(!body.contains("javascript"), "{body}");
        assert!(!body.contains("alert"), "{body}");
        assert!(
            !body.contains("Inicio") && !body.contains("Compra ya") && !body.contains("Aviso legal"),
            "{body}"
        );
        // The title is the book's own heading, not repeated
        assert!(!body.contains("<h1>"), "{body}");

        let source = Url::parse("https://blog.example/posts/leer").unwrap();
        let png = {
            let mut data = Vec::new();
            image::DynamicImage::new_rgb8(20, 10)
                .write_to(&mut std::io::Cursor::new(&mut data), image::ImageFormat::Png)
                .unwrap();
            data
        };
        let picture = prepare_picture(&png).unwrap();
        assert_eq!(picture.extension, "png");
        let epub = build_epub(&article, &source, &[Some(picture.clone())], Some(&picture)).unwrap();

        // A valid EPUB the library reads like any book
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("a.epub");
        std::fs::write(&path, &epub).unwrap();
        let meta = crate::metadata::read_metadata(&path);
        assert_eq!(meta.title.as_deref(), Some("Cómo leer más"));
        assert_eq!(meta.authors, vec!["Ana Pérez".to_string()]);
        assert_eq!(meta.identifier.as_deref(), Some("https://blog.example/posts/leer"));
        assert_eq!(meta.language.as_deref(), Some("es"));
        assert!(meta.cover.is_some());

        let mut zip = zip::ZipArchive::new(std::io::Cursor::new(epub)).unwrap();
        assert_eq!(zip.file_names().next(), Some("mimetype"));
        let mut chapter = String::new();
        std::io::Read::read_to_string(&mut zip.by_name("OEBPS/article.xhtml").unwrap(), &mut chapter).unwrap();
        parse_xml(&chapter).expect("the chapter is well-formed XML");
        assert!(
            chapter.contains(r#"<img src="images/1.png" alt="Una foto &amp; más"/>"#),
            "{chapter}"
        );
        assert!(zip.by_name("OEBPS/images/1.png").is_ok());
        for name in ["OEBPS/content.opf", "OEBPS/nav.xhtml", "OEBPS/toc.ncx"] {
            let mut text = String::new();
            std::io::Read::read_to_string(&mut zip.by_name(name).unwrap(), &mut text).unwrap();
            parse_xml(&text).unwrap_or_else(|e| panic!("{name}: {e}"));
        }
    }

    #[test]
    fn a_picture_that_could_not_be_downloaded_is_left_out() {
        let url = Url::parse("https://blog.example/posts/leer").unwrap();
        let article = extract(PAGE, &url).unwrap();
        let epub = build_epub(&article, &url, &[None], None).unwrap();
        let mut zip = zip::ZipArchive::new(std::io::Cursor::new(epub)).unwrap();
        let mut chapter = String::new();
        std::io::Read::read_to_string(&mut zip.by_name("OEBPS/article.xhtml").unwrap(), &mut chapter).unwrap();
        assert!(!chapter.contains("<img") && !chapter.contains(IMAGE_START), "{chapter}");
        parse_xml(&chapter).unwrap();
    }

    #[test]
    fn tiny_pictures_are_left_out_and_large_ones_made_smaller() {
        let encode = |w, h, format| {
            let mut data = Vec::new();
            image::DynamicImage::new_rgb8(w, h)
                .write_to(&mut std::io::Cursor::new(&mut data), format)
                .unwrap();
            data
        };
        assert!(prepare_picture(&encode(1, 1, image::ImageFormat::Png)).is_none());
        let big = prepare_picture(&encode(3200, 100, image::ImageFormat::Jpeg)).unwrap();
        let (w, _) = image::ImageReader::new(std::io::Cursor::new(&big.data))
            .with_guessed_format()
            .unwrap()
            .into_dimensions()
            .unwrap();
        assert_eq!((w, big.mime), (MAX_SIDE, "image/jpeg"));
        assert!(prepare_picture(b"not a picture").is_none());
    }
}
