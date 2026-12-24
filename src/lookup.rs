//! Looks up book metadata by ISBN, title, or author on Open Library and Google Books.

use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;
use std::time::Duration;

const MAX_SEARCH_RESULTS: usize = 10;

#[derive(Clone, Debug, Default, Serialize, PartialEq)]
pub struct Found {
    pub source: String,
    pub title: Option<String>,
    pub authors: Vec<String>,
    pub publisher: Option<String>,
    pub date: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub subjects: Vec<String>,
    pub identifier: String,
    #[serde(rename = "coverUrl")]
    pub cover_url: Option<String>,
}

/// Hosts covers may be downloaded from (the lookup results only point to these).
pub const COVER_HOSTS: &[&str] = &[
    "covers.openlibrary.org",
    "books.google.com",
    "books.googleusercontent.com",
];

#[derive(Clone)]
pub struct Lookup {
    client: reqwest::Client,
    openlibrary_url: String,
    google_books_url: String,
}

/// Keeps digits (and a final X) so "978-84-376-0494-7" becomes "9788437604947".
pub fn normalize_isbn(input: &str) -> Option<String> {
    let isbn: String = input
        .chars()
        .filter(|c| c.is_ascii_digit() || *c == 'X' || *c == 'x')
        .map(|c| c.to_ascii_uppercase())
        .collect();
    let valid = match isbn.len() {
        10 => isbn[..9].chars().all(|c| c.is_ascii_digit()),
        13 => isbn.chars().all(|c| c.is_ascii_digit()),
        _ => false,
    };
    valid.then_some(isbn)
}

/// Detects when a free-text query is specifically an ISBN (10 or 13 digits,
/// allowing spaces, hyphens, and an optional `isbn:` / `urn:isbn:` prefix).
pub fn isbn_query(input: &str) -> Option<String> {
    let trimmed = input.trim();
    let lower = trimmed.to_ascii_lowercase();
    let rest = lower
        .strip_prefix("urn:isbn:")
        .or_else(|| lower.strip_prefix("isbn:"))
        .unwrap_or(&lower)
        .trim();
    if rest.is_empty() || !rest.chars().all(|c| c.is_ascii_digit() || matches!(c, '-' | ' ' | 'x')) {
        return None;
    }
    normalize_isbn(rest)
}

fn text(value: &Value) -> Option<String> {
    value.as_str().map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}

fn string_list(value: &Value) -> Vec<String> {
    value
        .as_array()
        .map(|items| items.iter().filter_map(text).collect())
        .unwrap_or_default()
}

fn full_title(title: Option<String>, subtitle: Option<String>) -> Option<String> {
    title.map(|t| match subtitle {
        Some(sub) => format!("{t}: {sub}"),
        None => t,
    })
}

fn parse_google_volume(info: &Value, fallback_isbn: Option<&str>) -> Option<Found> {
    let title = full_title(text(&info["title"]), text(&info["subtitle"]));
    title.as_ref()?;
    let cover_url = text(&info["imageLinks"]["thumbnail"])
        .or_else(|| text(&info["imageLinks"]["smallThumbnail"]))
        .map(|url| {
            let cleaned = url.replace("&edge=curl", "");
            if let Ok(parsed) = reqwest::Url::parse(&cleaned) {
                if parsed.scheme() == "http" && parsed.host_str().is_some_and(|h| COVER_HOSTS.contains(&h)) {
                    return cleaned.replacen("http://", "https://", 1);
                }
            }
            cleaned
        });
    let identifier = extract_google_isbn(info)
        .or_else(|| fallback_isbn.map(str::to_string))
        .unwrap_or_default();
    Some(Found {
        source: "Google Books".into(),
        title,
        authors: string_list(&info["authors"]),
        publisher: text(&info["publisher"]),
        date: text(&info["publishedDate"])
            .map(|d| crate::metadata::form_date(&d))
            .filter(|d| !d.is_empty()),
        description: text(&info["description"]).map(|d| crate::metadata::html_to_text(&d)),
        language: text(&info["language"])
            .map(|l| crate::metadata::form_language(&l))
            .filter(|l| !l.is_empty()),
        subjects: string_list(&info["categories"]).into_iter().take(8).collect(),
        identifier,
        cover_url,
    })
}

fn extract_google_isbn(info: &Value) -> Option<String> {
    let ids = info["industryIdentifiers"].as_array()?;
    let mut isbn10 = None;
    for item in ids {
        let kind = item["type"].as_str().unwrap_or_default();
        let Some(raw) = text(&item["identifier"]) else {
            continue;
        };
        let Some(norm) = normalize_isbn(&raw) else {
            continue;
        };
        if kind == "ISBN_13" || norm.len() == 13 {
            return Some(norm);
        }
        if (kind == "ISBN_10" || norm.len() == 10) && isbn10.is_none() {
            isbn10 = Some(norm);
        }
    }
    isbn10
}

fn pick_best_isbn(values: &[Value]) -> Option<String> {
    let mut isbn10 = None;
    for value in values {
        let Some(raw) = text(value) else {
            continue;
        };
        let Some(norm) = normalize_isbn(&raw) else {
            continue;
        };
        if norm.len() == 13 {
            return Some(norm);
        }
        if norm.len() == 10 && isbn10.is_none() {
            isbn10 = Some(norm);
        }
    }
    isbn10
}

fn parse_open_library_doc(doc: &Value) -> Option<Found> {
    let title = full_title(text(&doc["title"]), text(&doc["subtitle"]));
    title.as_ref()?;
    let year_from = |v: &Value| -> Option<String> {
        v.as_i64()
            .filter(|&y| y > 0)
            .map(|y| y.to_string())
            .or_else(|| text(v))
            .map(|d| crate::metadata::form_date(&d))
            .filter(|d| !d.is_empty())
    };
    let date = year_from(&doc["first_publish_year"]).or_else(|| {
        doc["publish_year"]
            .as_array()
            .and_then(|years| years.iter().find_map(year_from))
    });
    let identifier = doc["isbn"]
        .as_array()
        .and_then(|isbns| pick_best_isbn(isbns))
        .unwrap_or_default();
    let cover_url = doc["cover_i"]
        .as_u64()
        .filter(|&id| id > 0)
        .map(|id| format!("https://covers.openlibrary.org/b/id/{id}-L.jpg"));
    let language = doc["language"].as_array().and_then(|langs| {
        langs
            .iter()
            .filter_map(text)
            .map(|l| crate::metadata::form_language(&l))
            .find(|l| !l.is_empty())
    });
    Some(Found {
        source: "Open Library".into(),
        title,
        authors: string_list(&doc["author_name"]),
        publisher: string_list(&doc["publisher"]).into_iter().next(),
        date,
        description: None,
        language,
        subjects: string_list(&doc["subject"]).into_iter().take(8).collect(),
        identifier,
        cover_url,
    })
}

fn norm_key(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect()
}

fn merge_missing(primary: &mut Found, secondary: Found) {
    if primary.authors.is_empty() {
        primary.authors = secondary.authors;
    }
    if primary.publisher.is_none() {
        primary.publisher = secondary.publisher;
    }
    if primary.date.is_none() {
        primary.date = secondary.date;
    }
    if primary.description.is_none() {
        primary.description = secondary.description;
    }
    if primary.language.is_none() {
        primary.language = secondary.language;
    }
    if primary.subjects.is_empty() {
        primary.subjects = secondary.subjects;
    }
    if primary.identifier.is_empty() {
        primary.identifier = secondary.identifier;
    }
    if primary.cover_url.is_none() {
        primary.cover_url = secondary.cover_url;
    }
}

fn score_candidate(found: &Found, query_tokens: &[String], original_index: usize) -> i32 {
    let mut score = 0;
    let title_norm = found.title.as_deref().map(norm_key).unwrap_or_default();
    let authors_norm = norm_key(&found.authors.join(" "));
    let combined = format!("{title_norm} {authors_norm}");

    for token in query_tokens {
        if title_norm.contains(token) {
            score += 20;
        } else if authors_norm.contains(token) {
            score += 15;
        } else if combined.contains(token) {
            score += 5;
        }
    }
    if found.cover_url.is_some() {
        score += 10;
    }
    if !found.authors.is_empty() {
        score += 6;
    }
    if found.description.is_some() {
        score += 5;
    }
    if found.publisher.is_some() {
        score += 3;
    }
    if found.date.is_some() {
        score += 3;
    }
    if !found.identifier.is_empty() {
        score += 2;
    }
    // Slight preference for higher upstream rank
    score - (original_index as i32)
}

fn dedupe_and_rank(query: &str, open_library: Vec<Found>, google_books: Vec<Found>) -> Vec<Found> {
    // Interleave both providers so neither monopolizes the initial slots before ranking
    let mut interleaved = Vec::with_capacity(open_library.len() + google_books.len());
    let mut ol_iter = open_library.into_iter();
    let mut gb_iter = google_books.into_iter();
    loop {
        let a = ol_iter.next();
        let b = gb_iter.next();
        if a.is_none() && b.is_none() {
            break;
        }
        if let Some(item) = a {
            interleaved.push(item);
        }
        if let Some(item) = b {
            interleaved.push(item);
        }
    }

    let mut deduped: Vec<Found> = Vec::new();
    let mut seen_isbns: HashSet<String> = HashSet::new();
    let mut seen_title_author: Vec<(String, String, usize)> = Vec::new();

    for candidate in interleaved {
        let isbn = normalize_isbn(&candidate.identifier);
        let title_k = candidate.title.as_deref().map(norm_key).unwrap_or_default();
        let author_k = candidate.authors.first().map(|a| norm_key(a)).unwrap_or_default();

        let existing_idx = isbn
            .as_ref()
            .filter(|id| seen_isbns.contains(id.as_str()))
            .and_then(|id| {
                deduped
                    .iter()
                    .position(|d| normalize_isbn(&d.identifier).as_deref() == Some(id.as_str()))
            })
            .or_else(|| {
                if title_k.is_empty() {
                    return None;
                }
                seen_title_author
                    .iter()
                    .find(|(t, a, _)| *t == title_k && (*a == author_k || a.is_empty() || author_k.is_empty()))
                    .map(|(_, _, idx)| *idx)
            });

        if let Some(idx) = existing_idx {
            merge_missing(&mut deduped[idx], candidate);
            if let Some(id) = normalize_isbn(&deduped[idx].identifier) {
                seen_isbns.insert(id);
            }
        } else {
            let idx = deduped.len();
            if let Some(id) = isbn {
                seen_isbns.insert(id);
            }
            if !title_k.is_empty() {
                seen_title_author.push((title_k, author_k, idx));
            }
            deduped.push(candidate);
        }
    }

    let query_tokens: Vec<String> = query
        .split_whitespace()
        .map(norm_key)
        .filter(|t| t.len() >= 2)
        .collect();

    let mut scored: Vec<(i32, usize, Found)> = deduped
        .into_iter()
        .enumerate()
        .map(|(i, item)| (score_candidate(&item, &query_tokens, i), i, item))
        .collect();
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    scored
        .into_iter()
        .take(MAX_SEARCH_RESULTS)
        .map(|(_, _, item)| item)
        .collect()
}

impl Lookup {
    pub fn new(openlibrary_url: &str, google_books_url: &str) -> Self {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .user_agent(concat!(
                "OPDShelf/",
                env!("CARGO_PKG_VERSION"),
                " (+https://github.com/DanielPereod/opdshelf)"
            ))
            .build()
            .expect("HTTP client");
        Self {
            client,
            openlibrary_url: openlibrary_url.trim_end_matches('/').to_string(),
            google_books_url: google_books_url.trim_end_matches('/').to_string(),
        }
    }

    pub async fn isbn(&self, isbn: &str) -> Result<Option<Found>, String> {
        let isbn = normalize_isbn(isbn).ok_or("Invalid ISBN")?;
        let open_library = self.open_library(&isbn).await;
        if let Ok(Some(found)) = &open_library {
            return Ok(Some(found.clone()));
        }
        match self.google_books(&isbn).await {
            Ok(found) => Ok(found),
            Err(err) => open_library.and(Err(err)),
        }
    }

    /// Searches by ISBN (auto-detected) or by title/author across Open Library
    /// and Google Books in parallel, returning up to 10 deduplicated candidates.
    pub async fn search(&self, query: &str) -> Result<Vec<Found>, String> {
        let query = query.trim();
        if query.is_empty() {
            return Ok(Vec::new());
        }
        if let Some(isbn) = isbn_query(query) {
            return self.isbn(&isbn).await.map(|found| found.into_iter().collect());
        }
        let (ol, gb) = tokio::join!(self.search_open_library(query), self.search_google_books(query));
        match (ol, gb) {
            (Err(ol_err), Err(gb_err)) => Err(format!("Open Library: {ol_err}; Google Books: {gb_err}")),
            (ol_res, gb_res) => {
                let ol_items = match ol_res {
                    Ok(items) => items,
                    Err(err) => {
                        tracing::warn!("Open Library search failed: {err}");
                        Vec::new()
                    }
                };
                let gb_items = match gb_res {
                    Ok(items) => items,
                    Err(err) => {
                        tracing::warn!("Google Books search failed: {err}");
                        Vec::new()
                    }
                };
                Ok(dedupe_and_rank(query, ol_items, gb_items))
            }
        }
    }

    async fn get_json(&self, url: &str) -> Result<Value, String> {
        let response = self.client.get(url).send().await.map_err(|e| e.to_string())?;
        if !response.status().is_success() {
            return Err(format!("{url}: HTTP {}", response.status()));
        }
        response.json().await.map_err(|e| e.to_string())
    }

    async fn open_library(&self, isbn: &str) -> Result<Option<Found>, String> {
        let url = format!(
            "{}/api/books?bibkeys=ISBN:{isbn}&format=json&jscmd=data",
            self.openlibrary_url
        );
        let json = self.get_json(&url).await?;
        let Some(book) = json.get(format!("ISBN:{isbn}")) else {
            return Ok(None);
        };
        let names = |key: &str| -> Vec<String> {
            book[key]
                .as_array()
                .map(|items| items.iter().filter_map(|i| text(&i["name"])).collect())
                .unwrap_or_default()
        };
        let mut description = text(&book["notes"]).or_else(|| text(&book["notes"]["value"]));
        // The data API rarely has a description; the edition record sometimes does
        if description.is_none() {
            if let Ok(edition) = self
                .get_json(&format!("{}/isbn/{isbn}.json", self.openlibrary_url))
                .await
            {
                description = text(&edition["description"]).or_else(|| text(&edition["description"]["value"]));
            }
        }
        Ok(Some(Found {
            source: "Open Library".into(),
            title: full_title(text(&book["title"]), text(&book["subtitle"])),
            authors: names("authors"),
            publisher: names("publishers").into_iter().next(),
            date: text(&book["publish_date"])
                .map(|d| crate::metadata::form_date(&d))
                .filter(|d| !d.is_empty()),
            description,
            language: None,
            subjects: names("subjects").into_iter().take(8).collect(),
            identifier: isbn.to_string(),
            cover_url: text(&book["cover"]["large"]).or_else(|| text(&book["cover"]["medium"])),
        }))
    }

    async fn google_books(&self, isbn: &str) -> Result<Option<Found>, String> {
        let url = format!("{}/books/v1/volumes?q=isbn:{isbn}", self.google_books_url);
        let json = self.get_json(&url).await?;
        let Some(info) = json["items"].get(0).map(|item| &item["volumeInfo"]) else {
            return Ok(None);
        };
        let mut found = parse_google_volume(info, Some(isbn));
        if let Some(item) = found.as_mut() {
            item.identifier = isbn.to_string();
        }
        Ok(found)
    }

    async fn search_open_library(&self, query: &str) -> Result<Vec<Found>, String> {
        let base = format!("{}/search.json", self.openlibrary_url);
        let url = reqwest::Url::parse_with_params(
            &base,
            &[
                ("q", query),
                ("limit", "10"),
                (
                    "fields",
                    "title,subtitle,author_name,publisher,first_publish_year,publish_year,isbn,cover_i,subject,language",
                ),
            ],
        )
        .map_err(|e| e.to_string())?;
        let json = self.get_json(url.as_str()).await?;
        let Some(docs) = json["docs"].as_array() else {
            return Ok(Vec::new());
        };
        Ok(docs.iter().filter_map(parse_open_library_doc).collect())
    }

    async fn search_google_books(&self, query: &str) -> Result<Vec<Found>, String> {
        let base = format!("{}/books/v1/volumes", self.google_books_url);
        let url =
            reqwest::Url::parse_with_params(&base, &[("q", query), ("maxResults", "10")]).map_err(|e| e.to_string())?;
        let json = self.get_json(url.as_str()).await?;
        let Some(items) = json["items"].as_array() else {
            return Ok(Vec::new());
        };
        Ok(items
            .iter()
            .filter_map(|item| parse_google_volume(&item["volumeInfo"], None))
            .collect())
    }

    /// Downloads a cover found by a lookup. Only the known cover hosts are allowed,
    /// so the server cannot be used to fetch arbitrary URLs.
    pub async fn download_cover(&self, url: &str) -> Result<Vec<u8>, String> {
        let parsed = reqwest::Url::parse(url).map_err(|e| e.to_string())?;
        let host = parsed.host_str().unwrap_or_default();
        let allowed = parsed.scheme() == "https" && COVER_HOSTS.contains(&host)
            || url.starts_with(&format!("{}/", self.openlibrary_url))
            || url.starts_with(&format!("{}/", self.google_books_url));
        if !allowed {
            return Err(format!("covers cannot be downloaded from {host}"));
        }
        let response = self.client.get(parsed).send().await.map_err(|e| e.to_string())?;
        if !response.status().is_success() {
            return Err(format!("HTTP {}", response.status()));
        }
        let bytes = response.bytes().await.map_err(|e| e.to_string())?;
        if bytes.len() > 20 * 1024 * 1024 {
            return Err("cover too large".into());
        }
        Ok(bytes.to_vec())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn isbn_normalization() {
        assert_eq!(normalize_isbn("978-84-376-0494-7").as_deref(), Some("9788437604947"));
        assert_eq!(normalize_isbn("0-306-40615-x").as_deref(), Some("030640615X"));
        assert_eq!(
            normalize_isbn("urn:isbn:9788437604947").as_deref(),
            Some("9788437604947")
        );
        assert_eq!(normalize_isbn("12345"), None);
        assert_eq!(normalize_isbn("urn:uuid:1234"), None);
    }

    #[test]
    fn isbn_query_detection() {
        assert_eq!(isbn_query("978-84-376-0494-7").as_deref(), Some("9788437604947"));
        assert_eq!(isbn_query("0-306-40615-x").as_deref(), Some("030640615X"));
        assert_eq!(isbn_query("ISBN: 9788437604947").as_deref(), Some("9788437604947"));
        assert_eq!(isbn_query("urn:isbn:9788437604947").as_deref(), Some("9788437604947"));
        assert_eq!(isbn_query("1984 George Orwell"), None);
        assert_eq!(isbn_query("2001: A Space Odyssey 123456"), None);
        assert_eq!(isbn_query(""), None);
    }

    #[test]
    fn dedupes_and_merges_candidates_capped_at_ten() {
        let ol = vec![Found {
            source: "Open Library".into(),
            title: Some("Dune".into()),
            authors: vec!["Frank Herbert".into()],
            publisher: Some("Chilton".into()),
            date: Some("1965".into()),
            identifier: "9780441172719".into(),
            cover_url: Some("https://covers.openlibrary.org/b/id/1-L.jpg".into()),
            ..Default::default()
        }];
        let mut gb = vec![Found {
            source: "Google Books".into(),
            title: Some("Dune".into()),
            authors: vec!["Frank Herbert".into()],
            description: Some("Desert planet Arrakis.".into()),
            language: Some("en".into()),
            identifier: "9780441172719".into(),
            ..Default::default()
        }];
        for i in 0..12 {
            gb.push(Found {
                source: "Google Books".into(),
                title: Some(format!("Dune Guide {i}")),
                authors: vec![format!("Author {i}")],
                ..Default::default()
            });
        }

        let results = dedupe_and_rank("Dune Frank Herbert", ol, gb);
        assert_eq!(results.len(), 10);
        assert_eq!(results[0].title.as_deref(), Some("Dune"));
        assert_eq!(results[0].description.as_deref(), Some("Desert planet Arrakis."));
        assert_eq!(
            results[0].cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/1-L.jpg")
        );
    }

    #[tokio::test]
    async fn refuses_unknown_cover_hosts() {
        let lookup = Lookup::new("https://openlibrary.org", "https://www.googleapis.com");
        for url in [
            "http://169.254.169.254/latest",
            "https://evil.example/x.jpg",
            "http://covers.openlibrary.org/b/id/1-L.jpg",
            "file:///etc/passwd",
        ] {
            assert!(lookup.download_cover(url).await.is_err(), "{url}");
        }
    }
}
