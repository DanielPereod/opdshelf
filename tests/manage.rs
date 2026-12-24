//! What the apps use to manage the library: the server's information, editing a
//! book's details and the maintenance of the saved data, in JSON.

use axum::body::Body;
use axum::http::{header, Request, StatusCode};
use axum::Router;
use http_body_util::BodyExt;
use serde_json::{json, Value};
use std::collections::HashMap;
use tower::ServiceExt;

use opdshelf::{router, Config};

fn app(files: &[(&str, &str)]) -> (Router, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let books = dir.path().join("books");
    for (path, text) in files {
        let file = books.join(path);
        std::fs::create_dir_all(file.parent().unwrap()).unwrap();
        std::fs::write(file, text).unwrap();
    }
    let env: HashMap<&str, String> = [
        ("BOOKS_DIR", books.to_string_lossy().into_owned()),
        ("DATA_DIR", dir.path().join("data").to_string_lossy().into_owned()),
        ("WATCH", "false".into()),
    ]
    .into();
    (router(Config::from_lookup(|k| env.get(k).cloned())), dir)
}

async fn send(app: &Router, request: Request<Body>) -> (StatusCode, Value) {
    let response = app.clone().oneshot(request).await.unwrap();
    let status = response.status();
    let body = response.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
}

async fn get(app: &Router, uri: &str) -> (StatusCode, Value) {
    send(app, Request::get(uri).body(Body::empty()).unwrap()).await
}

async fn post(app: &Router, uri: &str, body: Value) -> (StatusCode, Value) {
    let request = Request::post(uri)
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from(body.to_string()))
        .unwrap();
    send(app, request).await
}

async fn edit(app: &Router, token: &str, fields: &[(&str, &str)], cover: Option<&[u8]>) -> (StatusCode, Value) {
    let mut body = Vec::new();
    for (name, value) in fields {
        body.extend(format!("--x\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n").bytes());
    }
    if let Some(image) = cover {
        body.extend(b"--x\r\nContent-Disposition: form-data; name=\"cover\"; filename=\"c.png\"\r\n\r\n");
        body.extend(image);
        body.extend(b"\r\n");
    }
    body.extend(b"--x--\r\n");
    let request = Request::post("/api/books/edit")
        .header(header::CONTENT_TYPE, "multipart/form-data; boundary=x")
        .header("x-csrf-token", token)
        .body(Body::from(body))
        .unwrap();
    send(app, request).await
}

async fn token(app: &Router) -> String {
    let (status, server) = get(app, "/api/server").await;
    assert_eq!(status, StatusCode::OK);
    server["csrf"].as_str().unwrap().to_string()
}

#[tokio::test]
async fn says_what_the_server_is() {
    let (app, _dir) = app(&[("a.txt", "one")]);
    let (status, server) = get(&app, "/api/server").await;
    assert_eq!(status, StatusCode::OK);
    assert!(server["version"]
        .as_str()
        .unwrap()
        .starts_with(env!("CARGO_PKG_VERSION")));
    assert_eq!(server["read_only"], false);
    assert_eq!(server["auth"], false);
    assert_eq!(server["articles_folder"], "Articles");
    assert!(server["formats"].as_array().unwrap().contains(&json!("epub")));
}

#[tokio::test]
async fn edits_and_restores_a_book() {
    let (app, _dir) = app(&[("Dir/a.txt", "one")]);
    let token = token(&app).await;
    let (status, form) = get(&app, "/api/books/edit?path=Dir%2Fa.txt").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(form["fields"]["title"], "a");
    assert_eq!(form["edited"], false);

    let fields = [
        ("path", "Dir/a.txt"),
        ("title", "New"),
        ("authors", "A; B"),
        ("date", "2019"),
    ];
    // A form can be sent from any page: without the token nothing is saved
    assert_eq!(edit(&app, "bad", &fields, None).await.0, StatusCode::FORBIDDEN);

    let mut png = std::io::Cursor::new(Vec::new());
    image::DynamicImage::new_rgb8(4, 6)
        .write_to(&mut png, image::ImageFormat::Png)
        .unwrap();
    let (status, saved) = edit(&app, &token, &fields, Some(png.get_ref())).await;
    assert_eq!(status, StatusCode::OK, "{saved}");
    assert_eq!(saved["fields"]["authors"], "A; B");
    assert_eq!(saved["edited"], true);
    assert!(saved["cover_url"].as_str().unwrap().starts_with("/cover/Dir/a.txt?v="));

    let (_, list) = get(&app, "/api/books").await;
    let book = &list["books"][0];
    assert_eq!(book["title"], "New");
    assert_eq!(book["edited"], true);
    assert_eq!(book["readable"], true);
    assert!(book["cover_version"].is_string());

    let (status, restored) = post(&app, "/api/books/reset", json!({ "path": "Dir/a.txt" })).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(restored["fields"]["title"], "a");
    assert_eq!(restored["edited"], false);

    for path in ["nope.txt", "../a.txt"] {
        let (status, error) = edit(&app, &token, &[("path", path), ("title", "x")], None).await;
        assert_eq!((status, &error["code"]), (StatusCode::NOT_FOUND, &json!("not_found")));
        let (status, _) = post(&app, "/api/books/reset", json!({ "path": path })).await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }
}

#[tokio::test]
async fn dismisses_duplicates_and_cleans() {
    let (app, dir) = app(&[("a.txt", "same words"), ("b/a.txt", "same words"), ("c.txt", "others")]);
    let data = dir.path().join("data");
    std::fs::write(
        data.join("marks.json"),
        r#"{"0123456789abcdef0123456789abcdef":{"state":"read","at":1}}"#,
    )
    .unwrap();
    // Opened again, so it reads the mark of a book that is not there
    let env: HashMap<&str, String> = [
        ("BOOKS_DIR", dir.path().join("books").to_string_lossy().into_owned()),
        ("DATA_DIR", data.to_string_lossy().into_owned()),
        ("WATCH", "false".into()),
    ]
    .into();
    drop(app);
    let app = router(Config::from_lookup(|k| env.get(k).cloned()));

    let (status, found) = get(&app, "/api/maintenance").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(found["groups"].as_array().unwrap().len(), 1);
    assert_eq!(found["orphanTotal"], 1);

    let key = found["groups"][0]["key"].clone();
    let (_, after) = post(&app, "/api/maintenance", json!({ "action": "dismiss", "key": key })).await;
    assert_eq!(after["groups"], json!([]));
    assert_eq!(after["dismissedCount"], 1);
    let (_, after) = post(&app, "/api/maintenance", json!({ "action": "undismiss" })).await;
    assert_eq!(after["groups"].as_array().unwrap().len(), 1);

    let (status, _) = post(&app, "/api/maintenance", json!({ "action": "clean", "what": "books" })).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (_, after) = post(&app, "/api/maintenance", json!({ "action": "clean", "what": "all" })).await;
    assert_eq!(after["orphanTotal"], 0);
}

#[tokio::test]
async fn an_empty_library_is_not_cleaned() {
    let (app, dir) = app(&[]);
    std::fs::create_dir_all(dir.path().join("books")).unwrap();
    let (status, error) = post(&app, "/api/maintenance", json!({ "action": "clean", "what": "all" })).await;
    assert_eq!(
        (status, &error["code"]),
        (StatusCode::CONFLICT, &json!("empty_library"))
    );
}

#[tokio::test]
async fn bulk_edit_partial_merge_tags_sequence_restore_and_missing_paths() {
    let (app, dir) = app(&[
        ("a.txt", "first book"),
        ("b.txt", "second book"),
        ("c.txt", "third book"),
    ]);
    let token = token(&app).await;

    // Seed book a with a custom title, subjects, publisher, and cover
    let mut png = std::io::Cursor::new(Vec::new());
    image::DynamicImage::new_rgb8(4, 6)
        .write_to(&mut png, image::ImageFormat::Png)
        .unwrap();
    let (status, _) = edit(
        &app,
        &token,
        &[
            ("path", "a.txt"),
            ("title", "Custom A"),
            ("publisher", "Keep Pub"),
            ("subjects", "Fantasy, Classic"),
        ],
        Some(png.get_ref()),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Seed book b with different subjects
    let (status, _) = edit(&app, &token, &[("path", "b.txt"), ("subjects", "Mystery, Typo")], None).await;
    assert_eq!(status, StatusCode::OK);

    // Trigger document id relinking via /api/books so document IDs are present
    let (status, _) = get(&app, "/api/books").await;
    assert_eq!(status, StatusCode::OK);

    // Validation errors
    let (status, err) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["a.txt"],
            "language": { "mode": "set", "value": "not-a-lang-code-way-too-long" }
        }),
    )
    .await;
    assert_eq!(
        (status, &err["code"]),
        (StatusCode::BAD_REQUEST, &json!("invalid_field"))
    );

    let (status, err) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["a.txt"],
            "date": { "mode": "set", "value": "2024/01/01" }
        }),
    )
    .await;
    assert_eq!(
        (status, &err["code"]),
        (StatusCode::BAD_REQUEST, &json!("invalid_field"))
    );

    // Bulk edit: set authors, series + sequential numbering, language, add tag, plus one missing path
    let (status, res) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["b.txt", "missing.txt", "a.txt", "c.txt"],
            "authors": { "mode": "set", "value": "Author One; Author Two" },
            "series": { "mode": "set", "value": "Saga" },
            "series_index_start": "1",
            "language": { "mode": "set", "value": "en-GB" },
            "date": { "mode": "set", "value": "2024-05" },
            "subjects": { "mode": "add", "value": "Sci-Fi, fantasy" }
        }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{res}");
    assert_eq!(res["updated"], json!(["b.txt", "a.txt", "c.txt"]));
    assert_eq!(res["failed"], json!(["missing.txt: not found"]));

    // Verify book a preserved custom title, publisher, and cover while gaining bulk edits
    let (_, a_form) = get(&app, "/api/books/edit?path=a.txt").await;
    assert_eq!(a_form["fields"]["title"], "Custom A");
    assert_eq!(a_form["fields"]["publisher"], "Keep Pub");
    assert_eq!(a_form["fields"]["authors"], "Author One; Author Two");
    assert_eq!(a_form["fields"]["series"], "Saga");
    assert_eq!(a_form["fields"]["seriesIndex"], "2");
    assert_eq!(a_form["fields"]["language"], "en-GB");
    assert_eq!(a_form["fields"]["date"], "2024-05");
    assert_eq!(a_form["fields"]["subjects"], "Fantasy, Classic, Sci-Fi");
    assert!(a_form["cover_url"].as_str().is_some());

    // Verify book b got series_index 1 and kept Mystery + Typo + added Sci-Fi + fantasy
    let (_, b_form) = get(&app, "/api/books/edit?path=b.txt").await;
    assert_eq!(b_form["fields"]["seriesIndex"], "1");
    assert_eq!(b_form["fields"]["subjects"], "Mystery, Typo, Sci-Fi, fantasy");

    // Verify book c got series_index 3
    let (_, c_form) = get(&app, "/api/books/edit?path=c.txt").await;
    assert_eq!(c_form["fields"]["seriesIndex"], "3");

    // Remove a tag across a and b without wiping unrelated subjects
    let (status, _) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["a.txt", "b.txt"],
            "subjects": { "mode": "remove", "value": "typo, SCI-FI" }
        }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (_, a_form) = get(&app, "/api/books/edit?path=a.txt").await;
    let (_, b_form) = get(&app, "/api/books/edit?path=b.txt").await;
    assert_eq!(a_form["fields"]["subjects"], "Fantasy, Classic");
    assert_eq!(b_form["fields"]["subjects"], "Mystery, fantasy");

    // Replace subjects and clear series on c
    let (status, _) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["c.txt"],
            "series": { "mode": "clear" },
            "subjects": { "mode": "replace", "value": "Essays, History" }
        }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (_, c_form) = get(&app, "/api/books/edit?path=c.txt").await;
    assert_eq!(c_form["fields"]["series"], Value::Null);
    assert_eq!(c_form["fields"]["seriesIndex"], Value::Null);
    assert_eq!(c_form["fields"]["subjects"], "Essays, History");

    // Bulk restore a and b
    let (status, res) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": ["a.txt", "b.txt"],
            "restore": true
        }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{res}");
    assert_eq!(res["updated"], json!(["a.txt", "b.txt"]));
    let (_, a_form) = get(&app, "/api/books/edit?path=a.txt").await;
    assert_eq!(a_form["edited"], false);
    assert_eq!(a_form["fields"]["title"], "a");
    assert!(dir.path().join("data/metadata.json").exists());
}

#[tokio::test]
async fn bulk_edit_50_books_and_read_only_library() {
    let dir = tempfile::tempdir().unwrap();
    let books = dir.path().join("books");
    std::fs::create_dir_all(&books).unwrap();
    let mut paths = Vec::new();
    for i in 0..50 {
        let name = format!("book-{i:02}.txt");
        std::fs::write(books.join(&name), format!("content {i}")).unwrap();
        paths.push(name);
    }

    let env: HashMap<&str, String> = [
        ("BOOKS_DIR", books.to_string_lossy().into_owned()),
        ("DATA_DIR", dir.path().join("data").to_string_lossy().into_owned()),
        ("WATCH", "false".into()),
    ]
    .into();
    let app = router(Config::from_lookup(|k| env.get(k).cloned()));

    let (status, res) = post(
        &app,
        "/api/books/bulk-edit",
        json!({
            "paths": paths,
            "series": { "mode": "set", "value": "Big Series" },
            "series_index_start": "1",
            "language": { "mode": "set", "value": "es" }
        }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{res}");
    assert_eq!(res["updated"].as_array().unwrap().len(), 50);
    assert_eq!(res["failed"], json!([]));

    let saved: Value = serde_json::from_slice(&std::fs::read(dir.path().join("data/metadata.json")).unwrap()).unwrap();
    assert_eq!(saved.as_object().unwrap().len(), 50);
    assert_eq!(saved["book-00.txt"]["series"], "Big Series");
    assert_eq!(saved["book-00.txt"]["series_index"], "1");
    assert_eq!(saved["book-49.txt"]["series_index"], "50");

    // A genuinely read-only BOOKS_DIR (not even root can create files in /proc)
    // must refuse bulk move with 403 read_only while allowing bulk-edit through.
    #[cfg(target_os = "linux")]
    {
        let ro_data = tempfile::tempdir().unwrap();
        let ro_env: HashMap<&str, String> = [
            ("BOOKS_DIR", "/proc/self/fdinfo".to_string()),
            ("DATA_DIR", ro_data.path().to_string_lossy().into_owned()),
            ("WATCH", "false".into()),
        ]
        .into();
        let ro_app = router(Config::from_lookup(|k| ro_env.get(k).cloned()));

        let (move_status, move_body) = post(
            &ro_app,
            "/api/books/move",
            json!({ "paths": ["book-00.txt"], "folder": "" }),
        )
        .await;
        assert_eq!(move_status, StatusCode::FORBIDDEN);
        assert_eq!(move_body["code"], "read_only");

        let (edit_status, edit_body) = post(
            &ro_app,
            "/api/books/bulk-edit",
            json!({
                "paths": ["missing.txt"],
                "language": { "mode": "set", "value": "es" }
            }),
        )
        .await;
        assert_eq!(edit_status, StatusCode::BAD_REQUEST, "{edit_body}");
        assert_eq!(edit_body["failed"], json!(["missing.txt: not found"]));
    }
}
