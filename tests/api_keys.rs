//! Read-only API keys: made and revoked from the panel, used with `Authorization: Bearer`.

use axum::body::Body;
use axum::http::{header, HeaderMap, Request, StatusCode};
use axum::Router;
use base64::Engine;
use http_body_util::BodyExt;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::io::Write;
use std::path::Path;
use tower::ServiceExt;

use opdshelf::{router, Config};

const USER: &str = "admin";
const PASS: &str = "secret";
/// KOReader's id of a file containing "book one"
const DOC: &str = "502000418ae95849b554660b1ee1d388";

struct TestApp {
    app: Router,
    dir: tempfile::TempDir,
}

fn app_with(auth: bool) -> TestApp {
    let dir = tempfile::tempdir().unwrap();
    let books = dir.path().join("books");
    std::fs::create_dir_all(&books).unwrap();
    std::fs::write(books.join("One.epub"), b"book one").unwrap();
    let mut env = HashMap::new();
    env.insert("BOOKS_DIR".to_string(), books.to_string_lossy().into_owned());
    env.insert("WATCH".into(), "false".into());
    if auth {
        env.insert("ADMIN_USERNAME".into(), USER.into());
        env.insert("ADMIN_PASSWORD".into(), PASS.into());
    }
    TestApp {
        app: router(Config::from_lookup(|k| env.get(k).cloned())),
        dir,
    }
}

fn basic() -> String {
    format!(
        "Basic {}",
        base64::engine::general_purpose::STANDARD.encode(format!("{USER}:{PASS}"))
    )
}

impl TestApp {
    async fn send(&self, request: Request<Body>) -> (StatusCode, HeaderMap, Value) {
        let response = self.app.clone().oneshot(request).await.unwrap();
        let status = response.status();
        let headers = response.headers().clone();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        (status, headers, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    /// A request with `authorization` (Basic, Bearer or none) and a JSON body.
    async fn call(
        &self,
        method: &str,
        uri: &str,
        authorization: Option<&str>,
        body: Option<Value>,
    ) -> (StatusCode, HeaderMap, Value) {
        let mut request = Request::builder().method(method).uri(uri);
        if let Some(value) = authorization {
            request = request.header(header::AUTHORIZATION, value);
        }
        if body.is_some() {
            request = request.header(header::CONTENT_TYPE, "application/json");
        }
        let body = body.map_or_else(Body::empty, |b| Body::from(b.to_string()));
        self.send(request.body(body).unwrap()).await
    }

    async fn csrf(&self) -> String {
        let request = Request::get("/admin")
            .header(header::AUTHORIZATION, basic())
            .body(Body::empty())
            .unwrap();
        let response = self.app.clone().oneshot(request).await.unwrap();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        let html = String::from_utf8(body.to_vec()).unwrap();
        let start = html.find(r#"data-csrf=""#).unwrap() + 11;
        html[start..start + html[start..].find('"').unwrap()].to_string()
    }

    /// Makes a key from the panel and answers it with its id.
    async fn create_key(&self, name: &str) -> (String, String) {
        let csrf = self.csrf().await;
        let request = Request::post("/api/keys")
            .header(header::AUTHORIZATION, basic())
            .header(header::CONTENT_TYPE, "application/json")
            .header("x-csrf-token", csrf)
            .body(Body::from(json!({ "name": name }).to_string()))
            .unwrap();
        let (status, _, body) = self.send(request).await;
        assert_eq!(status, StatusCode::CREATED, "{body}");
        (
            body["secret"].as_str().unwrap().to_string(),
            body["key"]["id"].as_str().unwrap().to_string(),
        )
    }

    async fn add_highlight(&self) {
        let highlight =
            json!({ "id": "kobo-1", "text": "It was a dark and stormy night", "note": "Classic", "updated": 0 });
        let (status, _, _) = self
            .call(
                "PUT",
                &format!("/api/annotations/{DOC}"),
                Some(&basic()),
                Some(json!({ "device": "Kobo", "device_id": "kobo", "annotations": [highlight] })),
            )
            .await;
        assert_eq!(status, StatusCode::OK);
    }
}

#[tokio::test]
async fn a_key_reads_the_highlights_but_changes_nothing() {
    let app = app_with(true);
    app.add_highlight().await;
    let (key, _) = app.create_key("Notes app").await;
    assert!(key.starts_with("opds_"));
    let bearer = format!("Bearer {key}");

    let (status, headers, list) = app.call("GET", "/api/annotations", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK, "{list}");
    // A key makes no session
    assert!(!headers.contains_key(header::SET_COOKIE));
    assert_eq!(list["books"][0]["document"], DOC);
    let (status, _, book) = app
        .call("GET", &format!("/api/annotations/{DOC}"), Some(&bearer), None)
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(book["annotations"][0]["id"], "kobo-1");
    for uri in ["/api/highlights", "/api/progress", &format!("/api/progress/{DOC}")] {
        assert_eq!(
            app.call("GET", uri, Some(&bearer), None).await.0,
            StatusCode::OK,
            "{uri}"
        );
    }
    assert_eq!(
        app.call("HEAD", "/api/annotations", Some(&bearer), None).await.0,
        StatusCode::OK
    );

    // Writing, or anything outside what it reads, is refused in JSON
    let (status, _, body) = app
        .call(
            "PUT",
            &format!("/api/annotations/{DOC}"),
            Some(&bearer),
            Some(json!({ "annotations": [{ "id": "kobo-1", "deleted": true, "updated": i64::MAX / 2 }] })),
        )
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(body["code"], "scope");
    for (method, uri) in [
        ("GET", "/admin"),
        ("GET", "/api/keys"),
        ("GET", "/download/One.epub"),
        ("GET", "/opds/books"),
        ("DELETE", "/api/devices/kobo"),
    ] {
        let (status, _, body) = app.call(method, uri, Some(&bearer), None).await;
        assert_eq!(status, StatusCode::FORBIDDEN, "{method} {uri}");
        assert_eq!(body["code"], "scope", "{method} {uri}");
    }
    let (_, _, book) = app
        .call("GET", &format!("/api/annotations/{DOC}"), Some(&bearer), None)
        .await;
    assert_eq!(book["annotations"][0]["text"], "It was a dark and stormy night");

    // Listed with when it was last used, and only its hash on disk
    let (_, _, keys) = app.call("GET", "/api/keys", Some(&basic()), None).await;
    assert_eq!(keys["keys"][0]["name"], "Notes app");
    assert!(keys["keys"][0]["last_used"].is_i64());
    assert!(keys["keys"][0].get("hash").is_none());
    let saved = std::fs::read_to_string(app.dir.path().join("books/.opdshelf/api-keys.json")).unwrap();
    assert!(!saved.contains(&key[5..]));

    // Its live feed shows up on the devices page with the key's name
    let request = Request::get("/api/progress/events")
        .header(header::AUTHORIZATION, &bearer)
        .body(Body::empty())
        .unwrap();
    let events = app.app.clone().oneshot(request).await.unwrap();
    assert_eq!(events.status(), StatusCode::OK);
    let (_, _, devices) = app.call("GET", "/api/devices", Some(&basic()), None).await;
    let names: Vec<_> = devices["devices"]
        .as_array()
        .unwrap()
        .iter()
        .map(|d| d["device"].clone())
        .collect();
    assert!(names.contains(&json!("Notes app")), "{devices}");
    drop(events);
}

#[tokio::test]
async fn a_revoked_or_wrong_key_is_turned_away_without_the_sign_in_window() {
    let app = app_with(true);
    let (key, id) = app.create_key("Script").await;
    let bearer = format!("Bearer {key}");
    assert_eq!(
        app.call("GET", "/api/annotations", Some(&bearer), None).await.0,
        StatusCode::OK
    );

    // Revoking needs the CSRF token
    let (status, _, _) = app
        .call("DELETE", &format!("/api/keys/{id}"), Some(&basic()), None)
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    let request = Request::delete(format!("/api/keys/{id}"))
        .header(header::AUTHORIZATION, basic())
        .header("x-csrf-token", app.csrf().await)
        .body(Body::empty())
        .unwrap();
    assert_eq!(app.send(request).await.0, StatusCode::OK);

    for authorization in [bearer.as_str(), "Bearer opds_made_up"] {
        let (status, headers, body) = app.call("GET", "/api/annotations", Some(authorization), None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        assert!(!headers.contains_key(header::WWW_AUTHENTICATE));
        assert_eq!(body["code"], "api_key");
    }
    // Without the CSRF token no key is made
    let (status, _, _) = app
        .call("POST", "/api/keys", Some(&basic()), Some(json!({ "name": "x" })))
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
}

#[tokio::test]
async fn the_list_of_highlights_has_the_books_details() {
    let app = app_with(true);
    app.add_highlight().await;
    let position = json!({ "progress": "5", "percentage": 0.4, "device": "Kobo", "device_id": "kobo" });
    app.call("PUT", &format!("/api/progress/{DOC}"), Some(&basic()), Some(position))
        .await;
    let (_, _, list) = app.call("GET", "/api/annotations", Some(&basic()), None).await;
    let book = &list["books"][0];
    assert_eq!(book["path"], "One.epub");
    assert_eq!(book["title"], "One");
    assert_eq!(book["authors"], "");
    assert_eq!(book["cover"], Value::Null);
    assert_eq!(book["status"], "reading");
    assert_eq!(book["percentage"], 0.4);
    assert_eq!(
        (book["highlights"].as_i64(), book["notes"].as_i64()),
        (Some(1), Some(1))
    );
}

#[tokio::test]
async fn without_sign_in_everything_stays_open() {
    let app = app_with(false);
    app.add_highlight().await;
    for authorization in [None, Some("Bearer opds_made_up")] {
        let (status, _, _) = app.call("GET", "/api/annotations", authorization, None).await;
        assert_eq!(status, StatusCode::OK);
        let (status, _, _) = app
            .call(
                "PUT",
                &format!("/api/progress/{DOC}"),
                authorization,
                Some(json!({ "progress": "1", "percentage": 0.1, "device_id": "x" })),
            )
            .await;
        assert_eq!(status, StatusCode::OK);
    }
}

fn write_epub(path: &Path, title: &str, author: &str, extra: &str, with_cover: bool) {
    let (cover_meta, cover_item) = if with_cover {
        (
            r#"<meta name="cover" content="c"/>"#,
            r#"<item id="c" href="cover.jpg" media-type="image/jpeg"/>"#,
        )
    } else {
        ("", "")
    };
    let opf = format!(
        r#"<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>{title}</dc:title><dc:creator>{author}</dc:creator>{extra}{cover_meta}</metadata><manifest>{cover_item}</manifest></package>"#
    );
    let mut zip = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
    let options = zip::write::SimpleFileOptions::default();
    let mut files: Vec<(&str, &[u8])> = vec![
        ("mimetype", b"application/epub+zip"),
        (
            "META-INF/container.xml",
            br#"<container><rootfiles><rootfile full-path="OPS/content.opf"/></rootfiles></container>"#,
        ),
        ("OPS/content.opf", opf.as_bytes()),
    ];
    if with_cover {
        files.push(("OPS/cover.jpg", b"JPEGDATA"));
    }
    for (name, data) in files {
        zip.start_file(name, options).unwrap();
        zip.write_all(data).unwrap();
    }
    zip.finish().unwrap();
}

#[tokio::test]
async fn a_key_reads_books_and_stats_and_joins_with_progress() {
    let app = app_with(true);
    let books_dir = app.dir.path().join("books");
    std::fs::create_dir_all(books_dir.join("SciFi")).unwrap();
    std::fs::create_dir_all(books_dir.join("Articles")).unwrap();
    write_epub(
        &books_dir.join("SciFi/Dune.epub"),
        "Dune",
        "Frank Herbert",
        concat!(
            "<dc:language>en</dc:language>",
            "<dc:publisher>Chilton</dc:publisher>",
            "<dc:identifier>978-0-441-17271-9</dc:identifier>",
            "<dc:description>Desert planet</dc:description>",
            "<dc:subject>Sci-Fi</dc:subject><dc:subject>Classic</dc:subject>",
            r#"<meta name="calibre:series" content="Dune Chronicles"/>"#,
            r#"<meta name="calibre:series_index" content="1"/>"#,
        ),
        true,
    );
    write_epub(
        &books_dir.join("Articles/Post.epub"),
        "Reading Notes",
        "Ada",
        "<dc:identifier>https://example.com/post</dc:identifier>",
        false,
    );

    // Record a progress entry for One.epub so we can cross-check document ids and stats
    let (status, _, _) = app
        .call(
            "PUT",
            &format!("/api/progress/{DOC}"),
            Some(&basic()),
            Some(json!({ "progress": "10", "percentage": 0.25, "device": "Kobo", "device_id": "kobo" })),
        )
        .await;
    assert_eq!(status, StatusCode::OK);

    let (key, _) = app.create_key("Dashboard").await;
    let bearer = format!("Bearer {key}");

    // Full catalog (books + articles by default)
    let (status, headers, body) = app.call("GET", "/api/books", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert!(!headers.contains_key(header::SET_COOKIE));
    let list = body["books"].as_array().unwrap();
    assert_eq!(list.len(), 3, "{body}");

    // Cross-reference document id with /api/progress
    let (_, _, progress) = app.call("GET", "/api/progress", Some(&bearer), None).await;
    let progress_doc = progress["books"][0]["document"].as_str().unwrap();
    let one = list.iter().find(|b| b["path"] == "One.epub").unwrap();
    assert_eq!(one["document"], progress_doc);
    assert_eq!(one["document"], DOC);
    assert_eq!(one["has_cover"], false);
    assert_eq!(one["cover_url"], Value::Null);
    assert_eq!(one["thumb_url"], Value::Null);
    assert_eq!(one["is_article"], false);
    assert!(one["modified"].is_i64());

    // Rich metadata fields on Dune.epub
    let dune = list.iter().find(|b| b["path"] == "SciFi/Dune.epub").unwrap();
    let dune_doc = dune["document"].as_str().unwrap();
    assert!(!dune_doc.is_empty());
    assert_eq!(dune["folder"], "SciFi");
    assert_eq!(dune["title"], "Dune");
    assert_eq!(dune["authors"], json!(["Frank Herbert"]));
    assert_eq!(dune["series"], "Dune Chronicles");
    assert_eq!(dune["series_index"], "1");
    assert_eq!(dune["language"], "en");
    assert_eq!(dune["publisher"], "Chilton");
    assert_eq!(dune["isbn"], "978-0-441-17271-9");
    assert_eq!(dune["description"], "Desert planet");
    assert_eq!(dune["tags"], json!(["Sci-Fi", "Classic"]));
    assert_eq!(dune["format"], "EPUB");
    assert_eq!(dune["mime"], "application/epub+zip");
    assert!(dune["size"].as_u64().unwrap() > 0);
    assert_eq!(dune["is_article"], false);
    assert_eq!(dune["has_cover"], true);
    assert_eq!(dune["cover_url"], "/cover/SciFi/Dune.epub");
    assert_eq!(dune["thumb_url"], "/thumb/SciFi/Dune.epub");

    // Article has is_article = true and non-ISBN identifier is not reported as isbn
    let article = list.iter().find(|b| b["path"] == "Articles/Post.epub").unwrap();
    assert_eq!(article["is_article"], true);
    assert_eq!(article["isbn"], Value::Null);
    assert_eq!(article["identifier"], "https://example.com/post");

    // Query filters: kind, folder, q
    let (status, _, only_books) = app.call("GET", "/api/books?kind=books", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(only_books["books"].as_array().unwrap().len(), 2);
    assert!(only_books["books"]
        .as_array()
        .unwrap()
        .iter()
        .all(|b| b["is_article"] == false));

    let (status, _, only_articles) = app.call("GET", "/api/books?kind=articles", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(only_articles["books"].as_array().unwrap().len(), 1);
    assert_eq!(only_articles["books"][0]["path"], "Articles/Post.epub");

    let (status, _, in_scifi) = app.call("GET", "/api/books?folder=SciFi", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(in_scifi["books"].as_array().unwrap().len(), 1);
    assert_eq!(in_scifi["books"][0]["path"], "SciFi/Dune.epub");

    let (status, _, in_root) = app.call("GET", "/api/books?folder=", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(in_root["books"].as_array().unwrap().len(), 1);
    assert_eq!(in_root["books"][0]["path"], "One.epub");

    let (status, _, searched) = app.call("GET", "/api/books?q=herbert", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(searched["books"].as_array().unwrap().len(), 1);
    assert_eq!(searched["books"][0]["title"], "Dune");

    // Single book lookup by document id
    let (status, _, single) = app
        .call("GET", &format!("/api/books/{dune_doc}"), Some(&bearer), None)
        .await;
    assert_eq!(status, StatusCode::OK, "{single}");
    assert_eq!(single["document"], dune_doc);
    assert_eq!(single["title"], "Dune");

    let (status, _, missing) = app
        .call(
            "GET",
            "/api/books/00000000000000000000000000000000",
            Some(&bearer),
            None,
        )
        .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    assert_eq!(missing["code"], "not_found");

    // Stats endpoints open to API keys
    let (status, _, stats) = app.call("GET", "/api/stats", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK, "{stats}");
    assert!(stats["today"].is_object());
    assert!(stats["streak"].is_object());
    assert!(stats["period"].is_object());

    let (status, _, today) = app.call("GET", "/api/stats/today", Some(&bearer), None).await;
    assert_eq!(status, StatusCode::OK, "{today}");
    assert!(today["seconds"].is_i64());
    assert!(today["sessions"].is_u64());
    assert!(today["streak"].is_u64());

    for uri in [
        "/api/books",
        &format!("/api/books/{dune_doc}"),
        "/api/stats",
        "/api/stats/today",
    ] {
        assert_eq!(
            app.call("HEAD", uri, Some(&bearer), None).await.0,
            StatusCode::OK,
            "HEAD {uri}"
        );
    }

    // Write endpoints under /api/books/* and admin stats remain forbidden for API keys
    for (method, uri, payload) in [
        (
            "POST",
            "/api/books/move",
            Some(json!({ "paths": ["One.epub"], "folder": "SciFi" })),
        ),
        ("POST", "/api/books/delete", Some(json!({ "paths": ["One.epub"] }))),
        (
            "POST",
            "/api/books/rename",
            Some(json!({ "path": "One.epub", "name": "Two.epub" })),
        ),
        ("GET", "/admin/stats", None),
        ("GET", "/api/books/move", None),
    ] {
        let (status, _, err) = app.call(method, uri, Some(&bearer), payload).await;
        assert_eq!(status, StatusCode::FORBIDDEN, "{method} {uri}");
        assert_eq!(err["code"], "scope", "{method} {uri}");
    }
}
