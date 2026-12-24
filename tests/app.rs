use axum::body::Body;
use axum::http::{header, Request, StatusCode};
use axum::Router;
use base64::Engine;
use http_body_util::BodyExt;
use std::collections::HashMap;
use std::io::Write;
use std::path::Path;
use tower::ServiceExt;

use opdshelf::{router, Config};

struct TestApp {
    app: Router,
    dir: tempfile::TempDir,
}

const USER: &str = "admin";
const PASS: &str = "secret";

fn app_with(vars: &[(&str, &str)]) -> TestApp {
    let dir = tempfile::tempdir().unwrap();
    let books = dir.path().join("books");
    std::fs::create_dir_all(&books).unwrap();
    let mut env: HashMap<String, String> = vars.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
    env.insert("BOOKS_DIR".into(), books.to_string_lossy().into_owned());
    // Tests write files and query right away, so rescan on every request
    env.entry("WATCH".into()).or_insert_with(|| "false".into());
    TestApp {
        app: router(Config::from_lookup(|k| env.get(k).cloned())),
        dir,
    }
}

fn app() -> TestApp {
    app_with(&[("ADMIN_USERNAME", USER), ("ADMIN_PASSWORD", PASS)])
}

fn basic() -> String {
    format!(
        "Basic {}",
        base64::engine::general_purpose::STANDARD.encode(format!("{USER}:{PASS}"))
    )
}

impl TestApp {
    fn books(&self) -> std::path::PathBuf {
        self.dir.path().join("books")
    }

    fn write(&self, rel: &str, data: &[u8]) {
        let path = self.books().join(rel);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, data).unwrap();
    }

    async fn send(&self, request: Request<Body>) -> (StatusCode, HashMap<String, String>, Vec<u8>) {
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

    async fn get(&self, uri: &str) -> (StatusCode, HashMap<String, String>, Vec<u8>) {
        self.send(
            Request::get(uri)
                .header(header::AUTHORIZATION, basic())
                .body(Body::empty())
                .unwrap(),
        )
        .await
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

    async fn post_form(&self, uri: &str, form: &[(&str, &str)]) -> (StatusCode, HashMap<String, String>, Vec<u8>) {
        let body = form
            .iter()
            .map(|(k, v)| {
                format!(
                    "{k}={}",
                    percent_encoding::utf8_percent_encode(v, percent_encoding::NON_ALPHANUMERIC)
                )
            })
            .collect::<Vec<_>>()
            .join("&");
        self.send(
            Request::post(uri)
                .header(header::AUTHORIZATION, basic())
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .body(Body::from(body))
                .unwrap(),
        )
        .await
    }

    async fn upload(
        &self,
        csrf: &str,
        folder: &str,
        files: &[(&str, &[u8])],
    ) -> (StatusCode, HashMap<String, String>, Vec<u8>) {
        let boundary = "XBOUNDARYX";
        let mut body = Vec::new();
        let mut part = |headers: String, data: &[u8]| {
            write!(body, "--{boundary}\r\n{headers}\r\n\r\n").unwrap();
            body.extend_from_slice(data);
            body.extend_from_slice(b"\r\n");
        };
        part("Content-Disposition: form-data; name=\"csrf\"".into(), csrf.as_bytes());
        part(
            "Content-Disposition: form-data; name=\"folder\"".into(),
            folder.as_bytes(),
        );
        for (name, data) in files {
            part(format!("Content-Disposition: form-data; name=\"books\"; filename=\"{name}\"\r\nContent-Type: application/octet-stream"), data);
        }
        write!(body, "--{boundary}--\r\n").unwrap();
        self.send(
            Request::post("/admin/upload")
                .header(header::AUTHORIZATION, basic())
                .header(
                    header::CONTENT_TYPE,
                    format!("multipart/form-data; boundary={boundary}"),
                )
                .body(Body::from(body))
                .unwrap(),
        )
        .await
    }
}

fn write_epub(path: &Path, title: &str, author: &str) {
    write_epub_with(path, title, author, "");
}

/// An EPUB with `extra` added to its metadata.
fn write_epub_with(path: &Path, title: &str, author: &str, extra: &str) {
    let opf = format!(
        r#"<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>{title}</dc:title><dc:creator>{author}</dc:creator><dc:description>&lt;img src=x onerror=alert(1)&gt;Hola</dc:description>{extra}<meta name="cover" content="c"/></metadata><manifest><item id="c" href="cover.jpg" media-type="image/jpeg"/></manifest></package>"#
    );
    let mut zip = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
    let options = zip::write::SimpleFileOptions::default();
    for (name, data) in [
        ("mimetype", b"application/epub+zip".as_slice()),
        (
            "META-INF/container.xml",
            br#"<container><rootfiles><rootfile full-path="OPS/content.opf"/></rootfiles></container>"#,
        ),
        ("OPS/content.opf", opf.as_bytes()),
        ("OPS/cover.jpg", b"JPEGDATA"),
    ] {
        zip.start_file(name, options).unwrap();
        zip.write_all(data).unwrap();
    }
    zip.finish().unwrap();
}

#[tokio::test]
async fn requires_auth_and_rejects_forged_cookies() {
    let t = app();
    for cookie in ["auth_session=valid", "opdshelf_session=valid"] {
        let (status, headers, _) = t
            .send(
                Request::get("/")
                    .header(header::COOKIE, cookie)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        assert!(headers["www-authenticate"].starts_with("Basic"));
    }
    let (status, headers, _) = t
        .send(
            Request::get("/admin")
                .header(header::ACCEPT, "text/html")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert_eq!(headers["location"], "/user/login");

    // Public routes
    for uri in ["/user/login", "/healthz", "/static/icon.png"] {
        let (status, _, _) = t.send(Request::get(uri).body(Body::empty()).unwrap()).await;
        assert_eq!(status, StatusCode::OK, "{uri}");
    }
}

// Signing in goes back to the page that asked for it, and only to a page of
// this server
#[tokio::test]
async fn login_returns_to_the_page_asked_for() {
    let t = app();
    let (status, headers, _) = t
        .send(
            Request::get("/admin/settings?tab=apps")
                .header(header::ACCEPT, "text/html")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert_eq!(headers["location"], "/user/login?next=/admin/settings%3Ftab%3Dapps");
    let html = String::from_utf8(
        t.send(
            Request::get("/user/login?next=/admin/settings%3Ftab%3Dapps")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .2,
    )
    .unwrap();
    assert!(html.contains(r#"name="next" value="/admin/settings?tab&#x3D;apps""#));

    let login = |next: &str| {
        Request::post("/user/login")
            .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
            .body(Body::from(format!("username={USER}&password={PASS}&next={next}")))
            .unwrap()
    };
    let (_, headers, _) = t.send(login("%2Fread%2Fa.epub%3Fx%3D1")).await;
    assert_eq!(headers["location"], "/read/a.epub?x=1");
    for evil in [
        "%2F%2Fevil.com",
        "https%3A%2F%2Fevil.com",
        "%2F%5Cevil.com",
        "%2Fuser%2Flogout",
    ] {
        let (_, headers, _) = t.send(login(evil)).await;
        assert_eq!(headers["location"], "/admin", "{evil}");
    }
}

#[tokio::test]
async fn login_sets_a_working_session_and_logout_needs_csrf() {
    let t = app();
    let (status, headers, _) = t
        .send(
            Request::post("/user/login")
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .body(Body::from(format!("username={USER}&password=wrong")))
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(headers["location"].contains("error"));
    assert!(!headers.contains_key("set-cookie"));

    let (_, headers, _) = t
        .send(
            Request::post("/user/login")
                .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
                .body(Body::from(format!("username={USER}&password={PASS}")))
                .unwrap(),
        )
        .await;
    let cookie = headers["set-cookie"].split(';').next().unwrap().to_string();
    assert!(headers["set-cookie"].contains("HttpOnly"));
    let (status, _, _) = t
        .send(
            Request::get("/admin")
                .header(header::COOKIE, &cookie)
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::OK);

    let (status, _, _) = t.post_form("/user/logout", &[("csrf", "bad")]).await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    let csrf = t.csrf().await;
    let (status, headers, _) = t.post_form("/user/logout", &[("csrf", &csrf)]).await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(headers["set-cookie"].contains("Max-Age=0"));
}

#[tokio::test]
async fn path_traversal_is_rejected() {
    let t = app();
    std::fs::write(t.dir.path().join("secret.txt"), b"secret").unwrap();
    t.write("ok.txt", b"ok");
    for uri in [
        "/download/..%2Fsecret.txt",
        "/download/../secret.txt",
        "/download/%2E%2E/secret.txt",
        "/cover/..%2Fsecret.txt",
        "/info/..%2Fsecret.txt",
        "/download/.hidden.txt",
    ] {
        let (status, _, body) = t.get(uri).await;
        assert_ne!(body, b"secret", "{uri}");
        assert_ne!(status, StatusCode::OK, "{uri}");
    }
    let csrf = t.csrf().await;
    let (status, _, _) = t.upload(&csrf, "../outside", &[("x.epub", b"x")]).await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(!t.dir.path().join("outside").exists());
    t.upload(&csrf, "", &[("../escaped.txt", b"x")]).await;
    assert!(!t.dir.path().join("escaped.txt").exists());
    t.post_form("/admin/delete", &[("csrf", &csrf), ("path", "../secret.txt")])
        .await;
    assert!(t.dir.path().join("secret.txt").exists());
    t.post_form(
        "/admin/rename",
        &[
            ("csrf", &csrf),
            ("path", "ok.txt"),
            ("name", "moved"),
            ("folder", "../../tmp"),
        ],
    )
    .await;
    assert!(t.books().join("ok.txt").exists());
}

#[tokio::test]
async fn upload_rename_delete_flow() {
    let t = app();
    let csrf = t.csrf().await;

    let (status, _, _) = t.upload("wrong", "", &[("a.epub", b"x")]).await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert!(!t.books().join("a.epub").exists());

    let (status, headers, _) = t
        .upload(
            &csrf,
            "Saga/Tomo 1",
            &[("a.epub", b"one"), ("a.epub", b"two"), ("song.mp3", b"x")],
        )
        .await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(headers["location"].contains("notice"));
    assert!(headers["location"].contains("song.mp3"));
    assert_eq!(std::fs::read(t.books().join("Saga/Tomo 1/a.epub")).unwrap(), b"one");
    assert_eq!(std::fs::read(t.books().join("Saga/Tomo 1/a (1).epub")).unwrap(), b"two");
    assert!(!t.books().join("Saga/Tomo 1/song.mp3").exists());

    t.post_form(
        "/admin/rename",
        &[
            ("csrf", &csrf),
            ("path", "Saga/Tomo 1/a (1).epub"),
            ("name", "b"),
            ("folder", "Otra"),
        ],
    )
    .await;
    assert!(t.books().join("Otra/b.epub").exists());

    let (status, _, _) = t
        .post_form("/admin/delete", &[("csrf", "bad"), ("path", "Otra/b.epub")])
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    t.post_form("/admin/delete", &[("csrf", &csrf), ("path", "Otra/b.epub")])
        .await;
    assert!(!t.books().join("Otra/b.epub").exists());
}

#[tokio::test]
async fn two_uploads_of_the_same_name_at_once_do_not_replace_each_other() {
    let t = app();
    let csrf = t.csrf().await;
    let first = vec![b'a'; 200_000];
    let second = vec![b'b'; 200_000];
    let (files_one, files_two) = ([("same.epub", first.as_slice())], [("same.epub", second.as_slice())]);
    let (one, two) = tokio::join!(t.upload(&csrf, "", &files_one), t.upload(&csrf, "", &files_two));
    assert_eq!((one.0, two.0), (StatusCode::SEE_OTHER, StatusCode::SEE_OTHER));
    let mut kept = vec![
        std::fs::read(t.books().join("same.epub")).unwrap(),
        std::fs::read(t.books().join("same (1).epub")).unwrap(),
    ];
    kept.sort();
    assert_eq!(kept, vec![first, second], "both books are there, whole");
}

#[tokio::test]
async fn opds_catalog() {
    let t = app();
    write_epub(&t.books().join("quijote.epub"), "Don Quijote", "Cervantes");
    t.write("Comics/Saga/01 & co.cbz", b"not really a zip");
    t.write("notes.mp3", b"x");

    let root = t.text("/").await;
    roxmltree::Document::parse(&root).expect("root feed is valid XML");
    assert!(root.contains("kind=navigation"));
    assert!(root.contains("/opds/folders"));
    assert!(root.contains("/opds/authors"));

    let books = t.text("/opds/books?sort=name-asc").await;
    let doc = roxmltree::Document::parse(&books).expect("books feed is valid XML");
    let entries: Vec<_> = doc.descendants().filter(|n| n.has_tag_name("entry")).collect();
    assert_eq!(entries.len(), 2, "mp3 must be excluded");
    assert!(books.contains("<title>Don Quijote</title>"));
    assert!(books.contains("<name>Cervantes</name>"));
    assert!(books.contains("/download/Comics/Saga/01%20%26%20co.cbz"));
    assert!(books.contains("/cover/quijote.epub?v="));
    assert!(books.contains("/thumb/quijote.epub?v="));
    assert!(books.contains(r#"type="application/epub+zip""#));
    for updated in doc.descendants().filter(|n| n.has_tag_name("updated")) {
        chrono::DateTime::parse_from_rfc3339(updated.text().unwrap()).expect("RFC 3339 dates");
    }

    let folder = t.text("/opds/folders/Comics").await;
    assert!(folder.contains("/opds/folders/Comics/Saga"));
    assert!(t.text("/opds/folders/Comics/Saga").await.contains("01 &amp; co"));
    assert!(t.text("/opds/authors/Cervantes").await.contains("Don Quijote"));
    let search = t.text("/opds/search?q=quij").await;
    assert!(search.contains("Don Quijote") && !search.contains("01 &amp; co"));
    assert!(t.text("/opds/opensearch.xml").await.contains("{searchTerms}"));

    let (status, headers, _) = t.get("/?sort=name-asc").await;
    assert_eq!(status, StatusCode::TEMPORARY_REDIRECT);
    assert_eq!(headers["location"], "/opds/books?sort=name-asc");
}

#[tokio::test]
async fn pagination() {
    let t = app_with(&[("PAGE_SIZE", "2")]);
    for i in 0..5 {
        t.write(&format!("book{i}.txt"), b"x");
    }
    let page1 = t.text("/opds/books?sort=name-asc").await;
    assert!(page1.contains(r#"rel="next" href="http://localhost/opds/books?sort=name-asc&amp;page=2""#));
    assert!(page1.contains("<opensearch:totalResults>5</opensearch:totalResults>"));
    let page3 = t.text("/opds/books?sort=name-asc&page=3").await;
    assert!(page3.contains("book4") && !page3.contains("book0"));
    assert!(!page3.contains(r#"rel="next""#));
    // A feed's own address is the page it shows, not the first one
    assert!(
        page3.contains(r#"rel="self" href="http://localhost/opds/books?sort=name-asc&amp;page=3""#),
        "{page3}"
    );
    assert!(page1.contains(r#"rel="self" href="http://localhost/opds/books?sort=name-asc""#));
}

#[tokio::test]
async fn download_cover_and_info() {
    let t = app();
    write_epub(&t.books().join("q.epub"), "Q", "A");
    t.write("big.pdf", b"0123456789");

    let (status, headers, body) = t.get("/download/big.pdf").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, b"0123456789");
    assert_eq!(headers["content-type"], "application/pdf");
    assert!(headers["content-disposition"].contains("big.pdf"));

    let (status, headers, body) = t
        .send(
            Request::get("/download/big.pdf")
                .header(header::AUTHORIZATION, basic())
                .header(header::RANGE, "bytes=2-4")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(body, b"234");
    assert_eq!(headers["content-range"], "bytes 2-4/10");

    let (status, headers, body) = t.get("/cover/q.epub").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, b"JPEGDATA");
    assert_eq!(headers["content-type"], "image/jpeg");
    let (status, _, _) = t
        .send(
            Request::get("/cover/q.epub")
                .header(header::AUTHORIZATION, basic())
                .header(header::IF_NONE_MATCH, &headers["etag"])
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert_eq!(status, StatusCode::NOT_MODIFIED);
    let (status, _, _) = t.get("/cover/big.pdf").await;
    assert_eq!(status, StatusCode::NOT_FOUND);

    let info = t.text("/info/q.epub").await;
    assert!(info.contains("Hola"));
    assert!(!info.contains("<img src=x"), "descriptions must be escaped");
}

// The panel's script runs on an empty library too: an element it listens to
// without checking must be on the page, or the script stops there and the
// buttons to upload the first book do nothing.
#[tokio::test]
async fn the_panel_script_finds_its_elements_with_no_books() {
    let t = app();
    let html = t.text("/admin").await;
    assert!(html.contains("data-upload"), "the empty library offers to upload");
    let ids: std::collections::HashSet<&str> = html
        .split("id=\"")
        .skip(1)
        .filter_map(|rest| rest.split('"').next())
        .collect();
    // Listeners added when the script starts: a statement of its own, at the
    // first indent of the script's function
    let missing: Vec<&str> = html
        .lines()
        .filter_map(|line| line.strip_prefix("    $('"))
        .filter(|rest| rest.contains(".addEventListener("))
        .filter_map(|rest| rest.split('\'').next())
        .filter(|id| !ids.contains(id))
        .collect();
    assert!(
        missing.is_empty(),
        "used without a check but not on the page: {missing:?}"
    );
}

#[tokio::test]
async fn admin_escapes_filenames() {
    let t = app_with(&[]);
    t.write("it's <b>#1.txt", b"x");
    let html = t.text("/admin").await;
    assert!(!html.contains("<b>#1"));
    // The rows are built in the page from JSON, where `<` is escaped
    assert!(html.contains(r#""path":"it's \u003cb>#1.txt""#));
    // Without credentials the admin is open but forms still need the CSRF token
    let (status, _, _) = t
        .post_form("/admin/delete", &[("csrf", "x"), ("path", "it's <b>#1.txt")])
        .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
}

#[tokio::test]
async fn base_url_from_proxy_headers_or_config() {
    let t = app_with(&[]);
    let (_, _, body) = t
        .send(
            Request::get("/")
                .header("x-forwarded-proto", "https")
                .header("x-forwarded-host", "books.example.com")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    assert!(String::from_utf8(body)
        .unwrap()
        .contains("https://books.example.com/opds/books"));

    let t = app_with(&[("BASE_URL", "https://lib.example.org/")]);
    let (_, _, body) = t
        .send(Request::get("/").header("host", "evil").body(Body::empty()).unwrap())
        .await;
    assert!(String::from_utf8(body)
        .unwrap()
        .contains("https://lib.example.org/opds/books"));
}

#[tokio::test]
async fn opds_facets_reading_random_and_page_streaming() {
    let t = app();
    write_epub(&t.books().join("a.epub"), "Started", "Ana");
    write_epub(&t.books().join("b.epub"), "Done", "Ana");
    let mut zip = zip::ZipWriter::new(std::fs::File::create(t.books().join("comic.cbz")).unwrap());
    for page in ["1.png", "2.png", "3.png"] {
        zip.start_file(page, zip::write::SimpleFileOptions::default()).unwrap();
        zip.write_all(b"PNG").unwrap();
    }
    zip.finish().unwrap();

    for (file, percentage) in [("a.epub", 0.4), ("b.epub", 1.0)] {
        let document = opdshelf::progress::partial_md5(&t.books().join(file)).unwrap();
        let body = format!(r#"{{"progress":"5","percentage":{percentage},"device":"test","device_id":"t1"}}"#);
        let (status, _, _) = t
            .send(
                Request::put(format!("/api/progress/{document}"))
                    .header(header::AUTHORIZATION, basic())
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(body))
                    .unwrap(),
            )
            .await;
        assert_eq!(status, StatusCode::OK);
    }

    let titles = |xml: &str| -> Vec<String> {
        let doc = roxmltree::Document::parse(xml).expect("valid XML");
        doc.descendants()
            .filter(|n| n.has_tag_name("entry"))
            .filter_map(|e| e.children().find(|c| c.has_tag_name("title")).and_then(|c| c.text()))
            .map(str::to_string)
            .collect()
    };

    assert!(t.text("/").await.contains("/opds/reading"));
    assert_eq!(titles(&t.text("/opds/reading").await), ["Started"]);
    assert_eq!(titles(&t.text("/opds/books?status=reading").await), ["Started"]);
    assert_eq!(titles(&t.text("/opds/books?status=finished").await), ["Done"]);
    assert_eq!(titles(&t.text("/opds/books?status=unread").await), ["comic"]);
    assert_eq!(titles(&t.text("/opds/books?format=cbz").await), ["comic"]);
    assert_eq!(titles(&t.text("/opds/random?status=unread").await), ["comic"]);
    assert_eq!(titles(&t.text("/opds/random").await).len(), 3);

    let books = t.text("/opds/books?sort=name-asc&status=reading").await;
    assert!(books.contains(r#"rel="http://opds-spec.org/facet""#));
    assert!(books.contains(
        r#"href="http://localhost/opds/books?sort=name-asc&amp;status=reading" type="application/atom+xml;profile=opds-catalog;kind=acquisition" title="Reading" opds:facetGroup="Reading status" opds:activeFacet="true""#
    ));
    assert!(books.contains(r#"title="CBZ" opds:facetGroup="Format" thr:count="1""#));

    // OPDS-PSE: comics stream their pages through /page, counted from 0
    let all = t.text("/opds/books").await;
    assert!(all.contains(
        r#"<link rel="http://vaemendis.net/opds-pse/stream" href="http://localhost/page/comic.cbz?n={pageNumber}" type="image/jpeg" pse:count="3"/>"#
    ));
    assert_eq!(all.matches("opds-pse/stream").count(), 1, "only comics stream pages");
    let (status, _, body) = t.get("/page/comic.cbz?n=0").await;
    assert_eq!((status, body.as_slice()), (StatusCode::OK, b"PNG".as_slice()));

    // In Spanish for readers that ask for it
    let (_, _, root) = t
        .send(
            Request::get("/")
                .header(header::AUTHORIZATION, basic())
                .header(header::ACCEPT_LANGUAGE, "es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    let root = String::from_utf8(root).unwrap();
    assert!(root.contains("Seguir leyendo") && root.contains("Libros al azar"));
}

#[tokio::test]
async fn api_upload_saves_books_for_apps() {
    let t = app();
    let put = |uri: &str, data: &'static [u8], auth: bool| {
        let mut request = Request::put(uri);
        if auth {
            request = request.header(header::AUTHORIZATION, basic());
        }
        request.body(Body::from(data)).unwrap()
    };

    let (status, _, _) = t.send(put("/api/upload/a.epub", b"x", false)).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert!(!t.books().join("a.epub").exists());

    let (status, _, body) = t.send(put("/api/upload/Saga/Libro%20uno.epub", b"one", true)).await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(
        serde_json::from_slice::<serde_json::Value>(&body).unwrap()["path"],
        "Saga/Libro uno.epub"
    );
    // Never overwrites
    let (_, _, body) = t.send(put("/api/upload/Saga/Libro%20uno.epub", b"two", true)).await;
    assert_eq!(
        serde_json::from_slice::<serde_json::Value>(&body).unwrap()["path"],
        "Saga/Libro uno (1).epub"
    );
    assert_eq!(std::fs::read(t.books().join("Saga/Libro uno.epub")).unwrap(), b"one");

    let (status, _, _) = t.send(put("/api/upload/song.mp3", b"x", true)).await;
    assert_eq!(status, StatusCode::UNSUPPORTED_MEDIA_TYPE);
    let (status, _, _) = t.send(put("/api/upload/..%2Fout.epub", b"x", true)).await;
    assert_ne!(status, StatusCode::CREATED);
    assert!(!t.dir.path().join("out.epub").exists());

    // The new book is in the catalog right away
    assert!(t.text("/opds/folders/Saga").await.contains("Libro uno"));
}

#[tokio::test]
async fn settings_tabs_have_their_own_addresses() {
    let t = app();
    t.write("a.txt", b"x");
    for (uri, tab) in [
        ("/admin/settings", "general"),
        ("/admin/settings/apps", "apps"),
        ("/admin/settings/maintenance", "maintenance"),
        ("/admin/settings/about", "about"),
    ] {
        let html = t.text(uri).await;
        assert!(html.contains("<title>Settings - OPDShelf</title>"), "{uri}");
        assert!(
            html.contains(&format!(r#"data-settings-tab="{tab}" aria-current="page""#)),
            "{uri} marks its tab"
        );
        assert!(
            html.contains(&format!(r#"data-settings-panel="{tab}" >"#)),
            "{uri} shows its tab"
        );
        assert!(
            html.contains(r#"id="libraryView" tabindex="-1" hidden"#),
            "{uri} hides the library"
        );
        let nav = &html[html.find("settings-tabs").unwrap()..];
        let nav = &nav[..nav.find("</nav>").unwrap()];
        assert_eq!(nav.matches(r#"aria-current="page""#).count(), 1, "{uri} marks one tab");
    }
    let (status, _, _) = t.get("/admin/settings/nope").await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let (status, _, _) = t.get("/admin/settings/general").await;
    assert_eq!(status, StatusCode::NOT_FOUND, "General is /admin/settings");

    // General: theme, language and who is signed in
    let general = t.text("/admin/settings").await;
    assert!(general.contains(r#"data-theme-set="system""#) && general.contains(r#"data-lang-set="es""#));
    assert!(general.contains(&format!("<strong>{USER}</strong>")));
    let open = app_with(&[]);
    let general = open.text("/admin/settings").await;
    assert!(general.contains("<code>ADMIN_USERNAME</code>") && general.contains("<code>ADMIN_PASSWORD</code>"));

    // Apps: downloads and the QR code moved here from the Devices page
    let apps = t.text("/admin/settings/apps").await;
    assert!(apps.contains(r#"id="connectQr""#) && apps.contains(r#"href="/apps/opdshelf.apk""#));
    let devices = t.text("/admin/sync").await;
    assert!(devices.contains("<title>Devices - OPDShelf</title>"));
    assert!(devices.contains(r#"href="/admin/settings/apps" data-settings-tab="apps""#));

    // About: the version and the folders
    let about = t.text("/admin/settings/about").await;
    assert!(about.contains(env!("CARGO_PKG_VERSION")));
    if let Some(build) = option_env!("OPDSHELF_BUILD").filter(|build| !build.is_empty()) {
        assert!(about.contains(&format!("{} ({build})", env!("CARGO_PKG_VERSION"))));
    }
    let books = std::fs::canonicalize(t.books()).unwrap();
    assert!(about.contains(&books.display().to_string()));
    assert!(about.contains("Stable"));

    // In Spanish
    let (_, _, body) = t
        .send(
            Request::get("/admin/settings/apps")
                .header(header::AUTHORIZATION, basic())
                .header(header::COOKIE, "opdshelf_lang=es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    let spanish = String::from_utf8(body).unwrap();
    assert!(spanish.contains("<title>Ajustes - OPDShelf</title>"));
    assert!(spanish.contains("Apps y conexiones") && spanish.contains("Acerca de"));
}

#[tokio::test]
async fn the_book_panel_names_its_identifier() {
    let t = app();
    write_epub_with(
        &t.books().join("isbn.epub"),
        "With ISBN",
        "A",
        "<dc:identifier>978-0-316-76948-8</dc:identifier>",
    );
    write_epub_with(
        &t.books().join("uuid.epub"),
        "With uuid",
        "A",
        "<dc:identifier>urn:uuid:8f1d4b3c-0e3a-4a6f-9c1e-2b7d5a9e6f10</dc:identifier><dc:language>en</dc:language>",
    );
    let isbn = t.text("/info/isbn.epub?panel=1").await;
    assert!(isbn.contains("<dt>ISBN</dt>"));
    let uuid = t.text("/info/uuid.epub?panel=1").await;
    assert!(uuid.contains("<dt>Identifier</dt>") && !uuid.contains("<dt>ISBN</dt>"));
    assert!(
        uuid.contains(r#"data-lang-code="en""#),
        "the language is named in the browser"
    );
    assert!(uuid.contains("<dt>Metadata</dt>"));
    assert!(uuid.contains("data-bytes="), "the size is shown like in the list");
}

/// A books folder mounted read-only (a NAS share, a `:ro` volume) refuses
/// uploads with one clear answer, and the panel stops offering them, while
/// edits, which go to DATA_DIR, keep working.
#[cfg(target_os = "linux")]
#[tokio::test]
async fn a_read_only_books_folder_refuses_changes_clearly() {
    // Not even root can create files in /proc
    let data = tempfile::tempdir().unwrap();
    let env: HashMap<&str, String> = [
        ("BOOKS_DIR", "/proc/self/fdinfo".to_string()),
        ("DATA_DIR", data.path().to_string_lossy().into_owned()),
        ("WATCH", "false".to_string()),
    ]
    .into();
    let app = router(Config::from_lookup(|k| env.get(k).cloned()));
    let send = |request: Request<Body>| async {
        let response = app.clone().oneshot(request).await.unwrap();
        let status = response.status();
        let location = response
            .headers()
            .get(header::LOCATION)
            .map(|v| v.to_str().unwrap().to_string());
        let body = response.into_body().collect().await.unwrap().to_bytes();
        (status, location, String::from_utf8_lossy(&body).into_owned())
    };

    let (status, _, body) = send(Request::put("/api/upload/a.epub").body(Body::from("x")).unwrap()).await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&body).unwrap()["code"],
        "read_only"
    );

    let (status, _, _) = send(
        Request::post("/api/folders")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"path":"","name":"New"}"#))
            .unwrap(),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);

    // The forms of the panel go back to it with the reason
    let (status, location, _) = send(
        Request::post("/admin/delete")
            .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded")
            .body(Body::from("csrf=x&path=a.epub"))
            .unwrap(),
    )
    .await;
    assert_eq!(status, StatusCode::SEE_OTHER);
    assert!(location.unwrap().contains("read-only"));

    let (_, _, html) = send(
        Request::get("/admin")
            .header(header::ACCEPT_LANGUAGE, "es")
            .body(Body::empty())
            .unwrap(),
    )
    .await;
    assert!(html.contains("La carpeta de libros es de solo lectura"));
    assert!(!html.contains(r#"id="uploadBtn""#));
    assert!(html.contains(r#"data-read-only="true""#));
    let ro_start = html.find(r#"id="emptyOnboarding""#).expect("onboarding rendered");
    let ro_end = html[ro_start..].find("</section>").unwrap() + ro_start;
    let ro_onboarding = &html[ro_start..ro_end];
    assert!(!ro_onboarding.contains("data-upload"));
    assert!(ro_onboarding.contains("Los libros que pongas en la carpeta de libros aparecerán aquí automáticamente."));
    assert!(ro_onboarding.contains(r#"id="onboardingOpds""#));
    assert!(ro_onboarding.contains(r#"data-copy="onboardingOpds""#));
    assert!(ro_onboarding.contains(r#"href="/apps/opdshelf.koplugin.zip""#));
    assert!(html.contains("Conectar apps"));
}

#[tokio::test]
async fn empty_library_onboarding_and_connect_apps_shortcut() {
    let t = app();
    let html = t.text("/admin").await;

    // Sidebar has the top-level Connect apps shortcut
    assert!(html.contains(r#"<a class="nav-item" href="/admin/settings/apps" data-settings-tab="apps""#));
    assert!(html.contains("Connect apps"));

    // Empty writable library renders the two-step onboarding panel
    let start = html.find(r#"id="emptyOnboarding""#).expect("onboarding panel rendered");
    let end = html[start..].find("</section>").unwrap() + start;
    let onboarding = &html[start..end];
    assert!(onboarding.contains("Upload books") && onboarding.contains("data-upload"));
    assert!(onboarding.contains(r#"id="onboardingOpds""#) && onboarding.contains(r#"data-copy="onboardingOpds""#));
    assert!(onboarding.contains(&format!("User: {USER}")));
    assert!(onboarding.contains(r#"href="/apps/opdshelf.koplugin.zip""#));
    assert!(onboarding.contains(r#"href="/admin/settings/apps" data-settings-tab="apps""#));
    assert!(
        !onboarding.contains("/apps/connect.svg"),
        "QR code stays behind explicit action in Settings"
    );

    // Without auth, onboarding omits the username line
    let open = app_with(&[]);
    let open_html = open.text("/admin").await;
    let o_start = open_html.find(r#"id="emptyOnboarding""#).unwrap();
    let o_end = open_html[o_start..].find("</section>").unwrap() + o_start;
    assert!(!open_html[o_start..o_end].contains("User:"));

    // In Spanish
    let (_, _, body) = t
        .send(
            Request::get("/admin")
                .header(header::AUTHORIZATION, basic())
                .header(header::COOKIE, "opdshelf_lang=es")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
    let spanish = String::from_utf8(body).unwrap();
    assert!(spanish.contains("Conectar apps"));
    assert!(spanish.contains("Añade tus libros"));
    assert!(spanish.contains("Conecta tus apps de lectura"));
    assert!(spanish.contains("Descargar el plugin de KOReader"));

    // Once the library has a book, onboarding hides while the sidebar shortcut stays
    let non_empty = app();
    non_empty.write("first.txt", b"hello");
    let populated = non_empty.text("/admin").await;
    assert!(!populated.contains(r#"id="emptyOnboarding""#));
    assert!(populated.contains(r#"<a class="nav-item" href="/admin/settings/apps" data-settings-tab="apps""#));
}
