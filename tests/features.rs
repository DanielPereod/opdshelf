//! Metadata editing, ISBN lookup, covers, thumbnails and the web reader.

use axum::body::Body;
use axum::http::{header, Request, StatusCode};
use axum::routing::get;
use axum::{Json, Router};
use http_body_util::BodyExt;
use serde_json::json;
use std::collections::HashMap;
use std::io::Write;
use std::path::{Path, PathBuf};
use tower::ServiceExt;

use opdshelf::{router, Config};

struct TestApp {
    app: Router,
    dir: tempfile::TempDir,
}

type Res = (StatusCode, HashMap<String, String>, Vec<u8>);

fn app_with(vars: &[(&str, &str)]) -> TestApp {
    let dir = tempfile::tempdir().unwrap();
    let mut env: HashMap<String, String> = vars.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    env.insert(
        "BOOKS_DIR".into(),
        dir.path().join("books").to_string_lossy().into_owned(),
    );
    env.insert("WATCH".into(), "false".into());
    std::fs::create_dir_all(dir.path().join("books")).unwrap();
    TestApp {
        app: router(Config::from_lookup(|k| env.get(k).cloned())),
        dir,
    }
}

impl TestApp {
    fn books(&self) -> PathBuf {
        self.dir.path().join("books")
    }

    async fn send(&self, request: Request<Body>) -> Res {
        let response = self.app.clone().oneshot(request).await.unwrap();
        let status = response.status();
        let headers = response
            .headers()
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_str().unwrap_or("").to_string()))
            .collect();
        let body = response.into_body().collect().await.unwrap().to_bytes().to_vec();
        (status, headers, body)
    }

    async fn get(&self, uri: &str) -> Res {
        self.send(Request::get(uri).body(Body::empty()).unwrap()).await
    }

    async fn text(&self, uri: &str) -> String {
        let (status, _, body) = self.get(uri).await;
        assert_eq!(status, StatusCode::OK, "GET {uri}");
        String::from_utf8(body).unwrap()
    }

    async fn csrf(&self) -> String {
        let html = self.text("/admin").await;
        let start = html.find(r#"name="csrf" value=""#).unwrap() + 19;
        html[start..start + 64].to_string()
    }

    async fn multipart(&self, uri: &str, fields: &[(&str, &str)], file: Option<(&str, &[u8])>) -> Res {
        let boundary = "XBOUNDARYX";
        let mut body = Vec::new();
        for (name, value) in fields {
            write!(
                body,
                "--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n"
            )
            .unwrap();
        }
        if let Some((name, data)) = file {
            write!(body, "--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"; filename=\"c.png\"\r\nContent-Type: image/png\r\n\r\n").unwrap();
            body.extend_from_slice(data);
            body.extend_from_slice(b"\r\n");
        }
        write!(body, "--{boundary}--\r\n").unwrap();
        self.send(
            Request::post(uri)
                .header(
                    header::CONTENT_TYPE,
                    format!("multipart/form-data; boundary={boundary}"),
                )
                .body(Body::from(body))
                .unwrap(),
        )
        .await
    }

    async fn post_json(&self, uri: &str, body: &str) -> Res {
        self.send(
            Request::post(uri)
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(body.to_string()))
                .unwrap(),
        )
        .await
    }

    async fn post_form(&self, uri: &str, form: &str) -> Res {
        self.send(
            Request::post(uri)
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .body(Body::from(form.to_string()))
                .unwrap(),
        )
        .await
    }
}

fn png(width: u32, height: u32) -> Vec<u8> {
    let image = image::RgbImage::from_pixel(width, height, image::Rgb([10, 120, 200]));
    let mut out = Vec::new();
    image::DynamicImage::ImageRgb8(image)
        .write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
        .unwrap();
    out
}

fn write_zip(path: &Path, entries: &[(&str, &[u8])]) {
    let mut zip = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
    for (name, data) in entries {
        zip.start_file(*name, zip::write::SimpleFileOptions::default()).unwrap();
        zip.write_all(data).unwrap();
    }
    zip.finish().unwrap();
}

fn write_epub(path: &Path, cover: &[u8]) {
    let opf = r#"<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Original</dc:title><dc:creator>Autor Original</dc:creator><dc:identifier>978-84-376-0494-7</dc:identifier><meta name="cover" content="c"/></metadata><manifest><item id="c" href="cover.png" media-type="image/png"/></manifest></package>"#;
    write_zip(
        path,
        &[
            ("mimetype", b"application/epub+zip"),
            (
                "META-INF/container.xml",
                br#"<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>"#,
            ),
            ("content.opf", opf.as_bytes()),
            ("cover.png", cover),
        ],
    );
}

#[tokio::test]
async fn thumbnails_are_small_jpegs() {
    let t = app_with(&[]);
    write_epub(&t.books().join("b.epub"), &png(900, 1350));
    let (status, headers, body) = t.get("/thumb/b.epub").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers["content-type"], "image/jpeg");
    let thumb = image::load_from_memory(&body).unwrap();
    assert_eq!((thumb.width(), thumb.height()), (320, 480));
    // Cached on disk under DATA_DIR
    let cached = std::fs::read_dir(t.books().join(".opdshelf/cache/thumbs"))
        .unwrap()
        .count();
    assert_eq!(cached, 1);
    // The cache folder is hidden, so it is not listed as books
    assert!(!t.text("/opds/books").await.contains(".opdshelf"));
}

#[tokio::test]
async fn pdf_covers_when_poppler_is_installed() {
    if std::process::Command::new("pdftoppm").arg("-v").output().is_err() {
        eprintln!("poppler not installed, skipping");
        return;
    }
    let t = app_with(&[]);
    std::fs::write(
        t.books().join("doc.pdf"),
        "%PDF-1.1\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj 3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 300]>>endobj 4 0 obj<</Title(Informe)>>endobj\ntrailer<</Root 1 0 R/Info 4 0 R>>\n",
    )
    .unwrap();
    let feed = t.text("/opds/books").await;
    assert!(feed.contains("<title>Informe</title>"));
    assert!(feed.contains("/cover/doc.pdf?v="));
    let (status, headers, body) = t.get("/cover/doc.pdf").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers["content-type"], "image/jpeg");
    assert!(body.starts_with(&[0xff, 0xd8]));

    // A damaged PDF offers no cover that would fail to load
    std::fs::write(t.books().join("broken.pdf"), "not a pdf at all").unwrap();
    let feed = t.text("/opds/books").await;
    assert!(feed.contains("broken"));
    assert!(!feed.contains("/cover/broken.pdf"));
}

#[tokio::test]
async fn edit_metadata_and_cover() {
    let t = app_with(&[]);
    write_epub(&t.books().join("b.epub"), &png(10, 15));
    let csrf = t.csrf().await;

    let page = t.text("/admin/edit/b.epub").await;
    assert!(page.contains(r#"value="Original""#));
    assert!(
        page.contains(r#"value="9788437604947""#),
        "ISBN prefilled from the identifier"
    );

    let fields = [
        ("csrf", csrf.as_str()),
        ("path", "b.epub"),
        ("title", "Título nuevo"),
        ("authors", "Ana; Luis"),
        ("description", "<b>Hola</b>"),
        ("language", "es"),
        ("publisher", ""),
        ("subjects", "Novela, Clásicos"),
        ("date", ""),
        ("identifier", "978-84-376-0494-7"),
    ];
    let (status, _, _) = t
        .multipart("/admin/edit", &[("csrf", "bad"), ("path", "b.epub")], None)
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);

    let new_cover = png(40, 60);
    let (status, headers, _) = t.multipart("/admin/edit", &fields, Some(("cover", &new_cover))).await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(headers["location"].contains("notice=Saved"));

    // The book file is untouched; the edits live in DATA_DIR
    let saved: serde_json::Value =
        serde_json::from_slice(&std::fs::read(t.books().join(".opdshelf/metadata.json")).unwrap()).unwrap();
    assert_eq!(saved["b.epub"]["title"], "Título nuevo");
    assert!(
        saved["b.epub"].get("identifier").is_none(),
        "unchanged fields are not stored"
    );

    let feed = t.text("/opds/books").await;
    assert!(feed.contains("<title>Título nuevo</title>"));
    assert!(feed.contains("<name>Ana</name><") && feed.contains("<name>Luis</name>"));
    assert!(feed.contains(r#"term="Novela""#));
    let info = t.text("/info/b.epub").await;
    assert!(info.contains("&lt;b&gt;Hola&lt;/b&gt;"));
    let (_, headers, body) = t.get("/cover/b.epub").await;
    assert_eq!(headers["content-type"], "image/png");
    assert_eq!(body, new_cover);

    // Renaming keeps the edits
    t.post_form(
        "/admin/rename",
        &format!("csrf={csrf}&path=b.epub&name=renamed&folder=Sub"),
    )
    .await;
    assert!(t.text("/opds/books").await.contains("<title>Título nuevo</title>"));

    // Reset goes back to the file's metadata and removes the uploaded cover
    t.post_form("/admin/reset", &format!("csrf={csrf}&path=Sub%2Frenamed.epub"))
        .await;
    let feed = t.text("/opds/books").await;
    assert!(feed.contains("<title>Original</title>"));
    assert_eq!(
        std::fs::read_dir(t.books().join(".opdshelf/covers")).unwrap().count(),
        0
    );
}

async fn mock_catalog(open_library_has_book: bool) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let cover_url = format!("{base}/b/cover.png");
    let app = Router::new()
        .route(
            "/api/books",
            get(move || async move {
                if open_library_has_book {
                    Json(json!({ "ISBN:9788437604947": {
                        "title": "Cien años de soledad",
                        "authors": [{ "name": "Gabriel García Márquez" }],
                        "publishers": [{ "name": "Cátedra" }],
                        "publish_date": "2007",
                        "subjects": [{ "name": "Novela" }],
                        "cover": { "large": cover_url }
                    }}))
                } else {
                    Json(json!({}))
                }
            }),
        )
        .route(
            "/isbn/9788437604947.json",
            get(|| async { Json(json!({ "description": "Macondo." })) }),
        )
        .route(
            "/books/v1/volumes",
            get(|| async {
                Json(json!({ "items": [{ "volumeInfo": {
                    "title": "Desde Google", "authors": ["Autora"], "language": "es",
                    "description": "<p>Texto</p>", "categories": ["Fiction"]
                }}]}))
            }),
        )
        .route("/b/cover.png", get(|| async { png(30, 45) }));
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    base
}

#[tokio::test]
async fn isbn_lookup_and_cover_download() {
    let base = mock_catalog(true).await;
    let t = app_with(&[("OPENLIBRARY_URL", &base), ("GOOGLE_BOOKS_URL", &base)]);
    write_epub(&t.books().join("b.epub"), &png(10, 15));

    let (status, _, body) = t.get("/admin/lookup?isbn=978-84-376-0494-7").await;
    assert_eq!(status, StatusCode::OK);
    let found: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(found["title"], "Cien años de soledad");
    assert_eq!(found["authors"][0], "Gabriel García Márquez");
    assert_eq!(found["description"], "Macondo.");
    assert_eq!(found["source"], "Open Library");

    let (status, _, body) = t.get("/admin/lookup?isbn=123").await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(String::from_utf8_lossy(&body).contains("This is not a valid ISBN"));

    // With no catalog to ask, a message to show and not the HTTP client's error,
    // in the panel's language
    let offline = app_with(&[
        ("OPENLIBRARY_URL", "http://127.0.0.1:9"),
        ("GOOGLE_BOOKS_URL", "http://127.0.0.1:9"),
    ]);
    let (status, _, body) = offline
        .send(
            Request::get("/admin/lookup?isbn=9788437604947")
                .header(header::COOKIE, "opdshelf_lang=es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_GATEWAY);
    let error: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        error["error"],
        "No se puede conectar con Open Library ni con Google Books. Inténtalo más tarde."
    );

    let csrf = t.csrf().await;
    let cover_url = found["coverUrl"].as_str().unwrap();
    let (_, headers, _) = t
        .multipart(
            "/admin/edit",
            &[("csrf", &csrf), ("path", "b.epub"), ("cover_url", cover_url)],
            None,
        )
        .await;
    assert!(headers["location"].contains("notice=Saved"));
    let (_, _, body) = t.get("/cover/b.epub").await;
    assert_eq!(image::load_from_memory(&body).unwrap().width(), 30);

    // Covers can only come from the catalogs
    let (_, headers, _) = t
        .multipart(
            "/admin/edit",
            &[
                ("csrf", &csrf),
                ("path", "b.epub"),
                ("cover_url", "http://127.0.0.2:1/x.png"),
            ],
            None,
        )
        .await;
    assert!(headers["location"].contains("error="));
}

#[tokio::test]
async fn isbn_lookup_falls_back_to_google_books() {
    let base = mock_catalog(false).await;
    let t = app_with(&[("OPENLIBRARY_URL", &base), ("GOOGLE_BOOKS_URL", &base)]);
    let (status, _, body) = t.get("/admin/lookup?isbn=9788437604947").await;
    assert_eq!(status, StatusCode::OK);
    let found: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(found["source"], "Google Books");
    assert_eq!(found["title"], "Desde Google");
    assert_eq!(found["description"], "Texto");
}

#[tokio::test]
async fn title_and_author_search_merges_providers_and_detects_isbn() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let cover_url = format!("{base}/b/cover.png");
    let app = Router::new()
        .route(
            "/api/books",
            get({
                let cover_url = cover_url.clone();
                move || async move {
                    Json(json!({ "ISBN:9788437604947": {
                        "title": "Cien años de soledad",
                        "authors": [{ "name": "Gabriel García Márquez" }],
                        "publishers": [{ "name": "Cátedra" }],
                        "publish_date": "2007",
                        "cover": { "large": cover_url }
                    }}))
                }
            }),
        )
        .route(
            "/search.json",
            get(|axum::extract::Query(params): axum::extract::Query<std::collections::HashMap<String, String>>| async move {
                if params.get("q").is_some_and(|q| q.contains("Empty")) {
                    return Json(json!({ "docs": [] }));
                }
                Json(json!({ "docs": [
                    {
                        "title": "Dune",
                        "author_name": ["Frank Herbert"],
                        "publisher": ["Chilton Books"],
                        "first_publish_year": 1965,
                        "isbn": ["9780441172719"],
                        "cover_i": 12345,
                        "language": ["eng"],
                        "subject": ["Science fiction"]
                    },
                    {
                        "title": "Dune Messiah",
                        "author_name": ["Frank Herbert"],
                        "publisher": ["Putnam"],
                        "first_publish_year": 1969
                    }
                ]}))
            }),
        )
        .route(
            "/books/v1/volumes",
            get(move |axum::extract::Query(params): axum::extract::Query<std::collections::HashMap<String, String>>| {
                let cover_url = cover_url.clone();
                async move {
                    if params.get("q").is_some_and(|q| q.contains("Empty")) {
                        return Json(json!({ "totalItems": 0 }));
                    }
                    Json(json!({ "items": [
                        { "volumeInfo": {
                            "title": "Dune",
                            "authors": ["Frank Herbert"],
                            "publisher": "Ace",
                            "publishedDate": "1990-09-01",
                            "description": "<p>Arrakis.</p>",
                            "language": "en",
                            "industryIdentifiers": [{ "type": "ISBN_13", "identifier": "9780441172719" }],
                            "imageLinks": { "thumbnail": cover_url }
                        }},
                        { "volumeInfo": {
                            "title": "Children of Dune",
                            "authors": ["Frank Herbert"],
                            "publisher": "Berkley",
                            "publishedDate": "1976",
                            "description": "<p>Twin heirs.</p>"
                        }}
                    ]}))
                }
            }),
        );
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let t = app_with(&[("OPENLIBRARY_URL", &base), ("GOOGLE_BOOKS_URL", &base)]);
    write_epub(&t.books().join("with-isbn.epub"), &png(10, 15));
    let no_isbn_opf = r#"<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Dune</dc:title><dc:creator>Frank Herbert</dc:creator></metadata><manifest/></package>"#;
    write_zip(
        &t.books().join("no-isbn.epub"),
        &[
            ("mimetype", b"application/epub+zip"),
            (
                "META-INF/container.xml",
                br#"<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>"#,
            ),
            ("content.opf", no_isbn_opf.as_bytes()),
        ],
    );

    // Edit page pre-fills #lookupQuery with ISBN when available, or title + primary author otherwise
    let with_isbn_html = t.text("/admin/edit/with-isbn.epub?panel=1").await;
    assert!(with_isbn_html.contains(r#"id="lookupQuery""#));
    assert!(with_isbn_html.contains(r#"value="9788437604947""#));

    let no_isbn_html = t.text("/admin/edit/no-isbn.epub?panel=1").await;
    assert!(no_isbn_html.contains(r#"id="lookupQuery""#));
    assert!(no_isbn_html.contains(r#"value="Dune Frank Herbert""#));

    // Title/author search merges Open Library + Google Books and deduplicates overlapping ISBNs
    let (status, _, body) = t.get("/admin/lookup/search?q=Dune+Frank+Herbert").await;
    assert_eq!(status, StatusCode::OK);
    let data: serde_json::Value = serde_json::from_slice(&body).unwrap();
    let results = data["results"].as_array().unwrap();
    assert_eq!(results.len(), 3);
    assert_eq!(results[0]["title"], "Dune");
    assert_eq!(results[0]["description"], "Arrakis.");
    assert_eq!(
        results[0]["coverUrl"],
        "https://covers.openlibrary.org/b/id/12345-L.jpg"
    );
    let titles: Vec<&str> = results.iter().filter_map(|r| r["title"].as_str()).collect();
    assert!(titles.contains(&"Dune Messiah"));
    assert!(titles.contains(&"Children of Dune"));

    // Valid ISBN auto-detects exact ISBN lookup
    let (status, _, body) = t.get("/admin/lookup/search?q=978-84-376-0494-7").await;
    assert_eq!(status, StatusCode::OK);
    let data: serde_json::Value = serde_json::from_slice(&body).unwrap();
    let results = data["results"].as_array().unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0]["title"], "Cien años de soledad");
    assert_eq!(results[0]["source"], "Open Library");

    // No matches returns empty results list
    let (status, _, body) = t.get("/admin/lookup/search?q=EmptyQuery").await;
    assert_eq!(status, StatusCode::OK);
    let data: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(data["results"].as_array().unwrap().len(), 0);

    // Blank query returns HTTP 400 with localized Spanish message
    let (status, _, body) = t
        .send(
            Request::get("/admin/lookup/search?q=%20%20")
                .header(header::COOKIE, "opdshelf_lang=es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let err: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(err["error"], "Escribe un ISBN, título o autor");
}

#[tokio::test]
async fn title_search_degrades_gracefully_on_partial_provider_failure() {
    let ol_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let ol_base = format!("http://{}", ol_listener.local_addr().unwrap());
    let ol_app = Router::new().route("/search.json", get(|| async { StatusCode::INTERNAL_SERVER_ERROR }));
    tokio::spawn(async move { axum::serve(ol_listener, ol_app).await.unwrap() });

    let gb_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let gb_base = format!("http://{}", gb_listener.local_addr().unwrap());
    let gb_app = Router::new().route(
        "/books/v1/volumes",
        get(|| async {
            Json(json!({ "items": [{ "volumeInfo": {
                "title": "El sol también sale",
                "authors": ["Ernest Hemingway"],
                "publishedDate": "1926"
            }}]}))
        }),
    );
    tokio::spawn(async move { axum::serve(gb_listener, gb_app).await.unwrap() });

    // Open Library 500 -> Google Books results still returned
    let t = app_with(&[("OPENLIBRARY_URL", &ol_base), ("GOOGLE_BOOKS_URL", &gb_base)]);
    let (status, _, body) = t.get("/admin/lookup/search?q=El+sol").await;
    assert_eq!(status, StatusCode::OK);
    let data: serde_json::Value = serde_json::from_slice(&body).unwrap();
    let results = data["results"].as_array().unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0]["source"], "Google Books");
    assert_eq!(results[0]["title"], "El sol también sale");

    // Both providers failing -> HTTP 502 with localized error
    let offline = app_with(&[
        ("OPENLIBRARY_URL", &ol_base),
        ("GOOGLE_BOOKS_URL", "http://127.0.0.1:9"),
    ]);
    let (status, _, body) = offline
        .send(
            Request::get("/admin/lookup/search?q=El+sol")
                .header(header::COOKIE, "opdshelf_lang=es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_GATEWAY);
    let err: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        err["error"],
        "No se puede conectar con Open Library ni con Google Books. Inténtalo más tarde."
    );
}

#[tokio::test]
async fn web_reader() {
    let t = app_with(&[]);
    write_epub(&t.books().join("b.epub"), &png(10, 15));
    write_zip(
        &t.books().join("c.cbz"),
        &[("p10.png", &png(2, 2)), ("p2.png", &png(3, 3)), ("notes.txt", b"x")],
    );
    std::fs::write(t.books().join("t.txt"), "Hola <mundo>\nlínea dos").unwrap();
    std::fs::write(t.books().join("m.mobi"), "x").unwrap();

    assert!(t
        .text("/read/b.epub")
        .await
        .contains("/static/vendor/epubjs/epub.min.js"));
    let text = t.text("/read/t.txt").await;
    assert!(text.contains("Hola &lt;mundo&gt;") && text.contains("línea dos"));
    assert!(t.text("/read/c.cbz").await.contains(r#"data-path="c.cbz""#));
    let (status, _, _) = t.get("/read/m.mobi").await;
    assert_eq!(status, StatusCode::NOT_FOUND);

    let (_, _, body) = t.get("/pages/c.cbz").await;
    assert_eq!(serde_json::from_slice::<serde_json::Value>(&body).unwrap()["count"], 2);
    let (status, headers, body) = t.get("/page/c.cbz?n=0").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers["content-type"], "image/png");
    assert_eq!(
        image::load_from_memory(&body).unwrap().width(),
        3,
        "pages are in natural order"
    );
    let (status, _, _) = t.get("/page/c.cbz?n=2").await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let (status, _, _) = t.get("/pages/b.epub").await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    // A damaged comic is a file the reader can name, not a server failure
    std::fs::write(t.books().join("broken.cbz"), "not a zip").unwrap();
    let (status, _, _) = t.get("/pages/broken.cbz").await;
    assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY);

    // The reader loads the file inline
    let (_, headers, _) = t.get("/download/b.epub?inline=1").await;
    assert!(headers["content-disposition"].starts_with("inline"));
    let admin = t.text("/admin").await;
    assert!(admin.contains(r#""path":"b.epub","readable":"1""#));
    assert!(admin.contains(r#""path":"m.mobi","readable":"""#));
}

#[tokio::test]
async fn bulk_move_and_delete() {
    let t = app_with(&[]);
    for name in ["a.txt", "b.txt", "c.txt"] {
        std::fs::write(t.books().join(name), "x").unwrap();
    }
    let csrf = t.csrf().await;

    let (status, _, _) = t.post_form("/admin/bulk", "csrf=bad&action=delete&path=a.txt").await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert!(t.books().join("a.txt").exists());

    // The form repeats `path` for every selected book
    let (_, headers, _) = t
        .post_form(
            "/admin/bulk",
            &format!("csrf={csrf}&action=move&folder=Pila&path=a.txt&path=b.txt"),
        )
        .await;
    assert!(headers["location"].contains("notice"));
    assert!(t.books().join("Pila/a.txt").exists() && t.books().join("Pila/b.txt").exists());

    // A path outside the library is skipped and reported
    let (_, headers, _) = t
        .post_form(
            "/admin/bulk",
            &format!("csrf={csrf}&action=delete&path=Pila%2Fa.txt&path=..%2Fsecret.txt"),
        )
        .await;
    assert!(headers["location"].contains("error"));
    assert!(!t.books().join("Pila/a.txt").exists());
    assert!(t.books().join("c.txt").exists());

    let (_, headers, _) = t
        .post_form(
            "/admin/bulk",
            &format!("csrf={csrf}&action=move&folder=..%2Fout&path=c.txt"),
        )
        .await;
    assert!(headers["location"].contains("error"));
    assert!(t.books().join("c.txt").exists());
}

#[tokio::test]
async fn create_and_delete_folders() {
    let t = app_with(&[]);
    let csrf = t.csrf().await;

    let (status, _, _) = t.post_form("/admin/folder", "csrf=bad&action=create&name=Sport").await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert!(!t.books().join("Sport").exists());

    let (_, headers, _) = t
        .post_form("/admin/folder", &format!("csrf={csrf}&action=create&name=Sport"))
        .await;
    assert!(headers["location"].starts_with("/admin?folder=Sport&notice="));
    assert!(t.books().join("Sport").is_dir());
    // An empty folder shows up in the sidebar right away
    assert!(t.text("/admin").await.contains(r#"data-value="Sport""#));

    // Inside another folder
    t.post_form(
        "/admin/folder",
        &format!("csrf={csrf}&action=create&path=Sport&name=Running"),
    )
    .await;
    assert!(t.books().join("Sport/Running").is_dir());

    for bad in ["..", ".hidden", "a%2Fb", "%20"] {
        let (_, headers, _) = t
            .post_form("/admin/folder", &format!("csrf={csrf}&action=create&name={bad}"))
            .await;
        assert!(headers["location"].contains("error"), "{bad}");
    }
    let (_, headers, _) = t
        .post_form("/admin/folder", &format!("csrf={csrf}&action=create&path=..&name=x"))
        .await;
    assert!(headers["location"].contains("error"));

    // A folder with something in it stays
    std::fs::write(t.books().join("Sport/Running/a.txt"), "x").unwrap();
    let (_, headers, _) = t
        .post_form(
            "/admin/folder",
            &format!("csrf={csrf}&action=delete&path=Sport%2FRunning"),
        )
        .await;
    assert!(headers["location"].contains("error"));
    assert!(t.books().join("Sport/Running/a.txt").exists());
    std::fs::remove_file(t.books().join("Sport/Running/a.txt")).unwrap();
    let (_, headers, _) = t
        .post_form(
            "/admin/folder",
            &format!("csrf={csrf}&action=delete&path=Sport%2FRunning"),
        )
        .await;
    assert!(headers["location"].starts_with("/admin?folder=Sport&notice="));
    assert!(!t.books().join("Sport/Running").exists());
    // The root is never deleted
    let (_, headers, _) = t
        .post_form("/admin/folder", &format!("csrf={csrf}&action=delete&path="))
        .await;
    assert!(headers["location"].contains("error"));
    assert!(t.books().exists());
}

#[tokio::test]
async fn folders_api_for_the_apps() {
    let t = app_with(&[]);
    for name in ["a.txt", "b.txt"] {
        std::fs::write(t.books().join(name), "x").unwrap();
    }
    let (status, _, body) = t.post_json("/api/folders", r#"{"name":"Sport"}"#).await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(
        serde_json::from_slice::<serde_json::Value>(&body).unwrap()["path"],
        "Sport"
    );
    let (status, _, _) = t.post_json("/api/folders", r#"{"parent":"Sport","name":"../x"}"#).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let (status, _, body) = t
        .post_json("/api/books/move", r#"{"paths":["a.txt","b.txt"],"folder":"Sport"}"#)
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(serde_json::from_slice::<serde_json::Value>(&body).unwrap()["moved"], 2);
    assert!(t.books().join("Sport/a.txt").exists());

    let (_, _, body) = t.get("/api/folders").await;
    let list: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(list["folders"][0]["path"], "Sport");
    assert_eq!(list["folders"][0]["count"], 2);

    // Back to the root
    let (status, _, _) = t
        .post_json("/api/books/move", r#"{"paths":["Sport/a.txt"],"folder":""}"#)
        .await;
    assert_eq!(status, StatusCode::OK);
    assert!(t.books().join("a.txt").exists());
    let (status, _, _) = t
        .post_json("/api/books/move", r#"{"paths":["b.txt"],"folder":"../out"}"#)
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn inspector_panel_is_a_fragment() {
    let t = app_with(&[]);
    std::fs::write(t.books().join("a.txt"), "x").unwrap();
    let full = t.text("/info/a.txt").await;
    assert!(full.contains("<html") && full.contains(r#"href="/info/a.txt""#));
    let panel = t.text("/info/a.txt?panel=1").await;
    assert!(!panel.contains("<html") && panel.contains("/download/a.txt"));
    let edit = t.text("/admin/edit/a.txt?panel=1").await;
    assert!(!edit.contains("<html") && edit.contains(r#"name="csrf" value=""#));
}

#[tokio::test]
async fn series_from_edits_in_volume_order() {
    let t = app_with(&[]);
    for name in ["Ultimo.txt", "Primero.txt", "Segundo.txt", "Suelto.txt"] {
        std::fs::write(t.books().join(name), b"x").unwrap();
    }
    let csrf = t.csrf().await;
    for (path, index) in [("Ultimo.txt", "10"), ("Primero.txt", "1"), ("Segundo.txt", "2")] {
        let (status, _, _) = t
            .multipart(
                "/admin/edit",
                &[
                    ("csrf", csrf.as_str()),
                    ("path", path),
                    ("series", "La saga"),
                    ("series_index", index),
                ],
                None,
            )
            .await;
        assert_eq!(status, StatusCode::SEE_OTHER);
    }

    let root = t.text("/").await;
    assert!(root.contains("/opds/series") && root.contains("1 series"));
    let index = t.text("/opds/series").await;
    assert!(index.contains("<title>La saga</title>") && index.contains("3 books"));

    let feed = t.text("/opds/series/La%20saga").await;
    roxmltree::Document::parse(&feed).expect("series feed is valid XML");
    let order: Vec<_> = ["Primero", "Segundo", "Ultimo"]
        .iter()
        .map(|title| feed.find(&format!("<title>{title}</title>")).unwrap())
        .collect();
    assert!(order.windows(2).all(|w| w[0] < w[1]), "volume order");
    assert!(!feed.contains("Suelto"));
    assert!(feed.contains("<calibre:series>La saga</calibre:series><calibre:series_index>10</calibre:series_index>"));
    assert_eq!(t.get("/opds/series/Nada").await.0, StatusCode::NOT_FOUND);

    let info = t.text("/info/Ultimo.txt").await;
    assert!(info.contains("La saga</button> #10"));
    let edit = t.text("/admin/edit/Ultimo.txt").await;
    assert!(edit.contains(r#"name="series_index" id="f-series-index" value="10""#));
}
