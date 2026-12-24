//! Editing a book's metadata and cover from the admin panel, and the ISBN lookup.

use axum::extract::{Multipart, Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Json, Redirect, Response};
use axum::Form;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;

use crate::api_keys::{bad_csrf, csrf_ok};
use crate::library::Book;
use crate::lookup::normalize_isbn;
use crate::metadata::BookMeta;
use crate::paths;
use crate::store::MetaOverride;
use crate::web::{
    admin_redirect, api_error, book_json, fragment, library_data, page, with_selection, AdminQuery, AppState,
};

fn split_list(value: &str, separator: char) -> Vec<String> {
    value
        .split(separator)
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .collect()
}

fn edit_url(rel: &str) -> String {
    format!("/admin/edit/{}", paths::url_encode(rel))
}

/// The values the form starts with, as the panel and the Android app show them.
fn form_fields(book: &Book) -> serde_json::Value {
    let meta = &book.meta;
    json!({
        "title": book.title,
        "authors": meta.authors.join("; "),
        "description": meta.description,
        "language": meta.language.as_deref().map(crate::metadata::form_language),
        "publisher": meta.publisher,
        "subjects": meta.subjects.join(", "),
        "date": meta.date.as_deref().map(crate::metadata::form_date),
        "identifier": meta.identifier,
        "series": meta.series,
        "seriesIndex": meta.series_index,
    })
}

fn form_isbn(book: &Book) -> Option<String> {
    book.meta.identifier.as_deref().and_then(normalize_isbn)
}

fn form_lookup_query(book: &Book) -> String {
    if let Some(isbn) = form_isbn(book) {
        return isbn;
    }
    match book.meta.authors.first().map(|a| a.trim()).filter(|a| !a.is_empty()) {
        Some(author) => format!("{} {author}", book.title),
        None => book.title.clone(),
    }
}

pub async fn edit_page(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(path): Path<String>,
    Query(query): Query<AdminQuery>,
) -> Response {
    let Some(book) = state.library.book(&path).await else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let selection = json!({
        "book": book_json(&book),
        "tab": "edit",
        "editTab": true,
        "fields": form_fields(&book),
        "isbn": form_isbn(&book),
        "lookupQuery": form_lookup_query(&book),
    });
    if query.wants_panel() {
        return fragment(&state, &headers, "inspector", selection);
    }
    let data = with_selection(library_data(&state, &query).await, selection);
    page(
        &state,
        &headers,
        "admin",
        &format!("Edit {} - OPDShelf", book.title),
        data,
    )
}

/// Builds the override from the submitted form, keeping only the fields that
/// differ from the file, so later changes to the file still show up.
fn diff(form: &HashMap<String, String>, file: &BookMeta, file_title: &str) -> MetaOverride {
    let field = |name: &str| form.get(name).map(|v| v.trim().to_string()).unwrap_or_default();
    // Fields missing from the form are left untouched
    let present = |name: &str| form.contains_key(name);
    let changed = |name: &str, original: &Option<String>| {
        let value = field(name);
        (present(name) && value != original.clone().unwrap_or_default()).then_some(value)
    };
    let authors = split_list(&field("authors"), ';');
    let subjects = split_list(&field("subjects"), ',');
    let title = field("title");
    MetaOverride {
        title: (!title.is_empty() && title != file_title).then_some(title),
        authors: (present("authors") && authors != file.authors).then_some(authors),
        description: changed("description", &file.description),
        language: changed("language", &file.language),
        publisher: changed("publisher", &file.publisher),
        subjects: (present("subjects") && subjects != file.subjects).then_some(subjects),
        date: changed("date", &file.date),
        identifier: changed("identifier", &file.identifier),
        series: changed("series", &file.series),
        series_index: changed("series_index", &file.series_index),
        cover: None,
        document: None,
    }
}

/// What an edit form carries: its text fields and the cover uploaded with it.
struct EditForm {
    fields: HashMap<String, String>,
    cover: Option<Vec<u8>>,
}

async fn read_form(mut multipart: Multipart) -> Result<EditForm, String> {
    let mut form = EditForm {
        fields: HashMap::new(),
        cover: None,
    };
    while let Some(field) = multipart.next_field().await.map_err(|err| err.to_string())? {
        let name = field.name().unwrap_or_default().to_string();
        if name == "cover" {
            let bytes = field.bytes().await.map_err(|err| err.to_string())?;
            if !bytes.is_empty() {
                form.cover = Some(bytes.to_vec());
            }
        } else if let Ok(text) = field.text().await {
            form.fields.insert(name, text);
        }
    }
    Ok(form)
}

/// Why an edit was not saved.
enum EditError {
    NotFound,
    /// The new cover could not be fetched.
    Cover(String),
    Save(String),
}

impl EditError {
    fn message(&self) -> &str {
        match self {
            Self::NotFound => "Book not found",
            Self::Cover(text) | Self::Save(text) => text,
        }
    }
}

/// Saves the form as the edit of the book `rel` and its cover.
async fn apply(state: &AppState, rel: &str, form: EditForm) -> Result<(), EditError> {
    let Some(file_meta) = state.library.file_meta(rel).await else {
        return Err(EditError::NotFound);
    };
    let EditForm { fields, cover } = form;
    let file_title = file_meta.title.clone().unwrap_or_else(|| paths::stem(rel));
    let store = state.library.store().clone();

    let mut edit = diff(&fields, &file_meta, &file_title);
    let cover_url = fields.get("cover_url").map(|u| u.trim()).unwrap_or_default();
    let new_cover = if let Some(image) = cover {
        Some(image)
    } else if !cover_url.is_empty() {
        let image = state.lookup.download_cover(cover_url).await;
        Some(image.map_err(|err| EditError::Cover(format!("Cannot download the cover: {err}")))?)
    } else {
        None
    };
    // One save at a time: two at once of the same book would each take the other's cover for the
    // old one and delete it, leaving the edit pointing at a cover that is gone
    static ONE_AT_A_TIME: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    let _one_at_a_time = ONE_AT_A_TIME.lock().await;
    let previous = store.get(rel).unwrap_or_default();
    edit.cover = match new_cover {
        Some(image) => Some(
            store
                .save_cover(&image)
                .map_err(|err| EditError::Cover(format!("Cannot save the cover: {err}")))?,
        ),
        None if fields.get("remove_cover").is_some_and(|v| v == "1") => None,
        None => previous.cover,
    };

    let result = if edit == MetaOverride::default() {
        store.remove(rel)
    } else {
        // Which book it is stays noted, so it follows the file if it is renamed outside the panel
        edit.document = previous.document;
        store.set(rel, edit)
    };
    result.map_err(|err| EditError::Save(format!("Cannot save: {err}")))?;
    state.library.invalidate();
    tracing::info!("edited metadata of {rel}");
    Ok(())
}

pub async fn save(State(state): State<AppState>, multipart: Multipart) -> Response {
    let form = match read_form(multipart).await {
        Ok(form) => form,
        Err(err) => return (StatusCode::BAD_REQUEST, err).into_response(),
    };
    if !form.fields.get("csrf").is_some_and(|t| state.auth.check_csrf(t)) {
        return (StatusCode::FORBIDDEN, "Invalid CSRF token").into_response();
    }
    let path = form.fields.get("path").cloned().unwrap_or_default();
    let Some((rel, _)) = state.library.book_path(&path) else {
        return admin_redirect("", None, Some("Book not found"));
    };
    let message = match apply(&state, &rel, form).await {
        Ok(()) => crate::auth::flash::param("notice", "Saved"),
        Err(err @ EditError::NotFound) => return admin_redirect("", None, Some(err.message())),
        Err(err) => crate::auth::flash::param("error", err.message()),
    };
    Redirect::to(&format!("{}?{message}", edit_url(&rel))).into_response()
}

// ---------------------------------------------------------------------------
// The same for the apps, in JSON

fn no_book() -> Response {
    api_error(StatusCode::NOT_FOUND, "not_found", "Book not found")
}

/// What the edit form of a book starts with.
async fn api_form(state: &AppState, rel: &str) -> Response {
    let Some(book) = state.library.book(rel).await else {
        return no_book();
    };
    let cover = book.has_cover.then(|| {
        let version = crate::covers::version(&book);
        format!("/cover/{}?v={version}", paths::url_encode(&book.path))
    });
    Json(json!({
        "path": book.path,
        "fields": form_fields(&book),
        "isbn": form_isbn(&book),
        "edited": book.edited,
        "cover_url": cover,
    }))
    .into_response()
}

#[derive(Deserialize)]
pub struct BookPath {
    path: String,
}

pub async fn api_get(State(state): State<AppState>, Query(query): Query<BookPath>) -> Response {
    api_form(&state, &query.path).await
}

/// Saves the form (multipart, as the panel sends it). A form can be posted from
/// any page, so it needs the token in `X-CSRF-Token`.
pub async fn api_save(State(state): State<AppState>, headers: HeaderMap, multipart: Multipart) -> Response {
    if !csrf_ok(&state, &headers) {
        return bad_csrf();
    }
    let form = match read_form(multipart).await {
        Ok(form) => form,
        Err(err) => return api_error(StatusCode::BAD_REQUEST, "invalid_form", &err),
    };
    let path = form.fields.get("path").cloned().unwrap_or_default();
    let Some((rel, _)) = state.library.book_path(&path) else {
        return no_book();
    };
    match apply(&state, &rel, form).await {
        Ok(()) => api_form(&state, &rel).await,
        Err(EditError::NotFound) => no_book(),
        Err(EditError::Cover(err)) => api_error(StatusCode::BAD_GATEWAY, "cover", &err),
        Err(EditError::Save(err)) => api_error(StatusCode::INTERNAL_SERVER_ERROR, "io", &err),
    }
}

/// Drops the edits of a book, so it shows the file's own details again.
pub async fn api_reset(State(state): State<AppState>, Json(request): Json<BookPath>) -> Response {
    let Some((rel, _)) = state.library.book_path(&request.path) else {
        return no_book();
    };
    if let Err(err) = state.library.store().remove(&rel) {
        return api_error(StatusCode::INTERNAL_SERVER_ERROR, "io", &format!("Cannot reset: {err}"));
    }
    state.library.invalidate();
    api_form(&state, &rel).await
}

#[derive(Deserialize)]
pub struct ResetForm {
    csrf: String,
    path: String,
}

pub async fn reset(State(state): State<AppState>, Form(form): Form<ResetForm>) -> Response {
    if !state.auth.check_csrf(&form.csrf) {
        return (StatusCode::FORBIDDEN, "Invalid CSRF token").into_response();
    }
    let Some(rel) = paths::sanitize(&form.path) else {
        return admin_redirect("", None, Some("Book not found"));
    };
    if let Err(err) = state.library.store().remove(&rel) {
        return admin_redirect(paths::parent(&rel), None, Some(&format!("Cannot reset: {err}")));
    }
    state.library.invalidate();
    Redirect::to(&format!(
        "{}?{}",
        edit_url(&rel),
        crate::auth::flash::param("notice", "Restored the file's metadata")
    ))
    .into_response()
}

#[derive(Deserialize)]
pub struct LookupQuery {
    isbn: String,
}

pub async fn lookup(State(state): State<AppState>, headers: HeaderMap, Query(query): Query<LookupQuery>) -> Response {
    // The panel shows the error as it comes, so it is in the panel's language
    let lang = crate::i18n::Lang::from_headers(&headers);
    let error = |status: StatusCode, text: &str| (status, Json(json!({ "error": lang.text(text) }))).into_response();
    if normalize_isbn(&query.isbn).is_none() {
        return error(StatusCode::BAD_REQUEST, "This is not a valid ISBN");
    }
    match state.lookup.isbn(&query.isbn).await {
        Ok(Some(found)) => Json(found).into_response(),
        Ok(None) => error(StatusCode::NOT_FOUND, "No book found for this ISBN"),
        Err(err) => {
            tracing::warn!("ISBN lookup failed: {err}");
            error(
                StatusCode::BAD_GATEWAY,
                "Open Library and Google Books cannot be reached. Try again later.",
            )
        }
    }
}

#[derive(Deserialize)]
pub struct SearchQuery {
    q: String,
}

pub async fn lookup_search(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<SearchQuery>,
) -> Response {
    let lang = crate::i18n::Lang::from_headers(&headers);
    let error = |status: StatusCode, text: &str| (status, Json(json!({ "error": lang.text(text) }))).into_response();
    let q = query.q.trim();
    if q.is_empty() {
        return error(StatusCode::BAD_REQUEST, "Type an ISBN, title or author");
    }
    match state.lookup.search(q).await {
        Ok(results) => Json(json!({ "results": results })).into_response(),
        Err(err) => {
            tracing::warn!("Metadata search failed: {err}");
            error(
                StatusCode::BAD_GATEWAY,
                "Open Library and Google Books cannot be reached. Try again later.",
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_changed_fields_are_kept() {
        let file = BookMeta {
            title: Some("T".into()),
            authors: vec!["A".into()],
            description: Some("D".into()),
            ..Default::default()
        };
        let form: HashMap<String, String> = [
            ("title", "T"),
            ("authors", "A; B"),
            ("description", " D "),
            ("language", "es"),
            ("subjects", ""),
            ("date", ""),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
        let edit = diff(&form, &file, "T");
        assert_eq!(
            edit,
            MetaOverride {
                authors: Some(vec!["A".into(), "B".into()]),
                language: Some("es".into()),
                ..Default::default()
            }
        );
    }
}
