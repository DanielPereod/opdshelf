//! Articles saved from a web address: a page served here is saved as an EPUB in the
//! articles folder, listed apart from the books, and not saved twice.

use axum::body::Body;
use axum::http::{header, Request, StatusCode};
use axum::routing::get;
use axum::Router;
use http_body_util::BodyExt;
use std::collections::HashMap;
use tower::ServiceExt;

use crate::{router, Config};

const PAGE: &str = r#"<!DOCTYPE html><html lang="en"><head><title>Why we read slowly - The Paper</title>
<meta property="og:site_name" content="The Paper"><meta name="author" content="Jo Writer"></head>
<body><header><nav><a href="/">Home</a><a href="/news">News</a><a href="/sport">Sport</a></nav></header>
<aside class="sidebar"><h3>Most read</h3><ul><li><a href="/x">Something else</a></li></ul></aside>
<main><article><h1>Why we read slowly</h1>
<p>Reading slowly is not a flaw. Most people who read a lot read slowly, and remember more of what they read, because they take the time to think about each page.</p>
<p><img src="/picture.png" alt="A reader"></p>
<p>There is a long tradition of slow reading, from monks copying books by hand to the readers of today who keep a notebook beside them, writing down what struck them.</p>
<p>So the next time someone tells you to read faster, tell them that you are reading at the speed of thought, which is the only speed that matters, in the end.</p>
</article></main>
<footer>Subscribe to our newsletter · Privacy · Cookies</footer></body></html>"#;

fn picture() -> Vec<u8> {
    let mut data = Vec::new();
    image::DynamicImage::new_rgb8(64, 48)
        .write_to(&mut std::io::Cursor::new(&mut data), image::ImageFormat::Png)
        .unwrap();
    data
}

/// A web site with an article, a picture and a file that is not a page.
async fn site() -> String {
    let picture = picture();
    let app = Router::new()
        .route(
            "/article",
            get(|| async { ([(header::CONTENT_TYPE, "text/html; charset=utf-8")], PAGE) }),
        )
        .route(
            "/moved",
            get(|| async { axum::response::Redirect::permanent("/article") }),
        )
        .route(
            "/picture.png",
            get(move || {
                let picture = picture.clone();
                async move { ([(header::CONTENT_TYPE, "image/png")], picture) }
            }),
        )
        .route(
            "/file.zip",
            get(|| async { ([(header::CONTENT_TYPE, "application/zip")], vec![0u8; 16]) }),
        );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    format!("http://article.test:{}", addr.port())
}

struct TestApp {
    app: Router,
    dir: tempfile::TempDir,
}

impl TestApp {
    fn new() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let books = dir.path().join("books");
        std::fs::create_dir_all(&books).unwrap();
        let env: HashMap<String, String> = [
            ("BOOKS_DIR".to_string(), books.to_string_lossy().into_owned()),
            ("WATCH".to_string(), "false".to_string()),
        ]
        .into();
        Self {
            app: router(Config::from_lookup(|k| env.get(k).cloned())),
            dir,
        }
    }

    async fn send(&self, request: Request<Body>) -> (StatusCode, Vec<u8>) {
        let response = self.app.clone().oneshot(request).await.unwrap();
        let status = response.status();
        (
            status,
            response.into_body().collect().await.unwrap().to_bytes().to_vec(),
        )
    }

    async fn text(&self, uri: &str) -> String {
        let (status, body) = self.send(Request::get(uri).body(Body::empty()).unwrap()).await;
        assert_eq!(status, StatusCode::OK, "{uri}");
        String::from_utf8(body).unwrap()
    }

    async fn import(&self, url: &str) -> (StatusCode, serde_json::Value) {
        let (status, body) = self
            .send(
                Request::post("/api/articles")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::json!({ "url": url }).to_string()))
                    .unwrap(),
            )
            .await;
        (status, serde_json::from_slice(&body).unwrap())
    }
}

#[tokio::test]
async fn a_web_page_is_saved_as_an_epub_article() {
    let site = site().await;
    let app = TestApp::new();
    std::fs::write(app.dir.path().join("books/Novel.epub"), b"not really").unwrap();

    // Shared from a phone as a text with the address in it
    let (status, saved) = app.import(&format!("Why we read slowly {site}/article")).await;
    assert_eq!(status, StatusCode::CREATED, "{saved}");
    assert_eq!(saved["path"], "Articles/Why we read slowly.epub");
    assert_eq!(saved["title"], "Why we read slowly");
    assert_eq!(saved["existing"], false);

    let file = app.dir.path().join("books/Articles/Why we read slowly.epub");
    let mut zip = zip::ZipArchive::new(std::fs::File::open(&file).unwrap()).unwrap();
    let mut chapter = String::new();
    std::io::Read::read_to_string(&mut zip.by_name("OEBPS/article.xhtml").unwrap(), &mut chapter).unwrap();
    assert!(chapter.contains("Reading slowly is not a flaw"));
    assert!(
        chapter.contains(r#"<img src="images/1.png" alt="A reader"/>"#),
        "{chapter}"
    );
    for left_out in ["Most read", "Subscribe", "Sport"] {
        assert!(!chapter.contains(left_out), "{left_out} in {chapter}");
    }
    assert!(zip.by_name("OEBPS/images/1.png").is_ok());

    // The same page again, even through another address, is the one saved
    let (status, again) = app.import(&format!("{site}/moved")).await;
    assert_eq!(status, StatusCode::OK, "{again}");
    assert_eq!(again["existing"], true);
    assert_eq!(again["path"], "Articles/Why we read slowly.epub");
    assert_eq!(
        std::fs::read_dir(app.dir.path().join("books/Articles"))
            .unwrap()
            .count(),
        1
    );

    // Apart from the books in the catalog
    let root = app.text("/").await;
    assert!(root.contains("/opds/articles"), "{root}");
    let books = app.text("/opds/books").await;
    assert!(
        books.contains("Novel") && !books.contains("Why we read slowly"),
        "{books}"
    );
    let articles = app.text("/opds/articles").await;
    assert!(
        articles.contains("Why we read slowly") && !articles.contains("Novel"),
        "{articles}"
    );
    assert!(articles.contains("<name>Jo Writer</name>"), "{articles}");
    assert!(!app.text("/opds/authors").await.contains("Jo Writer"));
    // and in the panel
    let panel = app.text("/admin").await;
    assert!(panel.contains(r#"data-articles="Articles""#));
}

#[tokio::test]
async fn what_is_not_an_article_is_refused_with_a_reason() {
    let site = site().await;
    let app = TestApp::new();
    let (status, error) = app.import("just some words").await;
    assert_eq!(
        (status, error["code"].as_str()),
        (StatusCode::BAD_REQUEST, Some("invalid_url"))
    );
    let (status, error) = app.import(&format!("{site}/file.zip")).await;
    assert_eq!(
        (status, error["code"].as_str()),
        (StatusCode::UNSUPPORTED_MEDIA_TYPE, Some("not_html"))
    );
    let (status, error) = app.import(&format!("{site}/missing")).await;
    assert_eq!(
        (status, error["code"].as_str()),
        (StatusCode::BAD_GATEWAY, Some("fetch"))
    );
    assert!(!app.dir.path().join("books/Articles").exists());
}

#[tokio::test]
async fn local_pages_are_refused_before_connecting() -> Result<(), Box<dyn std::error::Error>> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let port = listener.local_addr()?.port();
    let application = TestApp::new();
    for host in ["127.0.0.1", "localhost", "[::ffff:127.0.0.1]"] {
        let address = format!("http://{host}:{port}/article");
        tokio::select! {
            connection = listener.accept() => panic!("Unexpected connection from {:?}", connection?.1),
            result = application.import(&address) => {
                assert_eq!(result.0, StatusCode::BAD_GATEWAY);
                assert_eq!(result.1["code"], "fetch");
            }
        }
    }
    assert!(
        tokio::time::timeout(std::time::Duration::from_millis(50), listener.accept())
            .await
            .is_err()
    );
    Ok(())
}

#[tokio::test]
async fn redirects_and_pictures_follow_the_same_destination_policy() -> Result<(), Box<dyn std::error::Error>> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let local_page = format!("http://{}/article", listener.local_addr()?);
    let redirect = axum::response::Redirect::temporary(&local_page);
    let website = Router::new().route("/", get(move || async move { redirect }));
    let server = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let address = format!("http://article.test:{}/", server.local_addr()?.port());
    tokio::spawn(async move { axum::serve(server, website).await });
    let application = TestApp::new();
    let client = super::client()?;
    let pictures = [reqwest::Url::parse(&local_page)?, reqwest::Url::parse(&address)?];
    tokio::select! {
        connection = listener.accept() => panic!("Unexpected connection from {:?}", connection?.1),
        () = async {
            assert_eq!(application.import(&address).await.0, StatusCode::BAD_GATEWAY);
            let downloaded = super::download_pictures(&client, &pictures).await;
            assert_eq!(downloaded.len(), 2);
            assert!(downloaded.iter().all(Option::is_none));
        } => {}
    }
    Ok(())
}
