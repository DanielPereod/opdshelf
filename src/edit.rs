//! Editing a book's metadata and cover from the admin panel, and the ISBN lookup.

use axum::extract::{Multipart, Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Json, Redirect, Response};
use axum::Form;
use serde::Deserialize;
use serde_json::json;
use std::collections::{HashMap, HashSet};

/// One metadata save at a time: two at once of the same book could otherwise
/// overwrite each other's edits or delete a newly uploaded cover.
static ONE_AT_A_TIME: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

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

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
#[serde(tag = "mode", rename_all = "lowercase")]
pub enum FieldOp {
    Keep,
    Set { value: String },
    Clear,
}

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
#[serde(tag = "mode", rename_all = "lowercase")]
pub enum SubjectsOp {
    Keep,
    Add { value: String },
    Remove { value: String },
    Replace { value: String },
    Clear,
}

#[derive(Debug, Default, Deserialize)]
pub struct BulkEditRequest {
    #[serde(default)]
    pub paths: Vec<String>,
    #[serde(default)]
    pub restore: bool,
    #[serde(default)]
    pub authors: Option<FieldOp>,
    #[serde(default)]
    pub series: Option<FieldOp>,
    #[serde(default)]
    pub series_index_start: Option<String>,
    #[serde(default)]
    pub publisher: Option<FieldOp>,
    #[serde(default)]
    pub language: Option<FieldOp>,
    #[serde(default)]
    pub date: Option<FieldOp>,
    #[serde(default)]
    pub subjects: Option<SubjectsOp>,
}

fn valid_date(value: &str) -> bool {
    let bytes = value.as_bytes();
    let digits = |slice: &[u8]| slice.iter().all(u8::is_ascii_digit);
    match bytes.len() {
        4 => digits(bytes),
        7 => digits(&bytes[0..4]) && bytes[4] == b'-' && digits(&bytes[5..7]),
        10 => {
            digits(&bytes[0..4])
                && bytes[4] == b'-'
                && digits(&bytes[5..7])
                && bytes[7] == b'-'
                && digits(&bytes[8..10])
        }
        _ => false,
    }
}

fn valid_language(value: &str) -> bool {
    let mut parts = value.split('-');
    let Some(primary) = parts.next() else {
        return false;
    };
    if !(2..=3).contains(&primary.len()) || !primary.bytes().all(|b| b.is_ascii_alphabetic()) {
        return false;
    }
    parts.all(|sub| (2..=8).contains(&sub.len()) && sub.bytes().all(|b| b.is_ascii_alphanumeric()))
}

fn parse_series_start(value: &str) -> Option<f64> {
    let trimmed = value.trim();
    if trimmed.is_empty() {
        return None;
    }
    let n: f64 = trimmed.parse().ok()?;
    (n.is_finite() && n >= 0.0).then_some(n)
}

fn format_series_index(start: f64, offset: usize) -> String {
    let value = start + offset as f64;
    if value.fract() == 0.0 {
        format!("{}", value as i64)
    } else {
        format!("{value:.6}")
            .trim_end_matches('0')
            .trim_end_matches('.')
            .to_string()
    }
}

fn dedup_tags(tags: Vec<String>) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for tag in tags {
        if seen.insert(tag.to_lowercase()) {
            out.push(tag);
        }
    }
    out
}

fn has_bulk_changes(request: &BulkEditRequest) -> bool {
    if request.restore {
        return true;
    }
    let field_changed = |op: &Option<FieldOp>| matches!(op, Some(FieldOp::Set { .. } | FieldOp::Clear));
    let subjects_changed = matches!(
        request.subjects,
        Some(SubjectsOp::Add { .. } | SubjectsOp::Remove { .. } | SubjectsOp::Replace { .. } | SubjectsOp::Clear)
    );
    field_changed(&request.authors)
        || field_changed(&request.series)
        || field_changed(&request.publisher)
        || field_changed(&request.language)
        || field_changed(&request.date)
        || subjects_changed
}

fn set_opt_string(target: &mut Option<String>, value: &str, file_value: &Option<String>) {
    let trimmed = value.trim();
    let original = file_value.as_deref().unwrap_or_default().trim();
    if trimmed == original {
        *target = None;
    } else {
        *target = Some(trimmed.to_string());
    }
}

fn apply_string_op(target: &mut Option<String>, op: &Option<FieldOp>, file_value: &Option<String>) {
    match op {
        None | Some(FieldOp::Keep) => {}
        Some(FieldOp::Set { value }) => set_opt_string(target, value, file_value),
        Some(FieldOp::Clear) => set_opt_string(target, "", file_value),
    }
}

/// Merges bulk operations into a book's existing `MetaOverride`, preserving
/// untouched fields, `cover`, and `document`. Returns `None` when the result
/// matches the file's own metadata and has no custom cover.
fn merge_bulk_override(
    previous: &MetaOverride,
    file_meta: &BookMeta,
    request: &BulkEditRequest,
    series_index: Option<&str>,
) -> Option<MetaOverride> {
    let mut effective = file_meta.clone();
    previous.apply(&mut effective);

    let mut next = previous.clone();

    match &request.authors {
        None | Some(FieldOp::Keep) => {}
        Some(FieldOp::Set { value }) => {
            let authors = split_list(value, ';');
            next.authors = (authors != file_meta.authors).then_some(authors);
        }
        Some(FieldOp::Clear) => {
            let empty = Vec::new();
            next.authors = (empty != file_meta.authors).then_some(empty);
        }
    }

    apply_string_op(&mut next.series, &request.series, &file_meta.series);
    match &request.series {
        Some(FieldOp::Set { value }) if !value.trim().is_empty() => {
            if let Some(index) = series_index {
                set_opt_string(&mut next.series_index, index, &file_meta.series_index);
            }
        }
        Some(FieldOp::Clear) => {
            set_opt_string(&mut next.series_index, "", &file_meta.series_index);
        }
        _ => {}
    }

    apply_string_op(&mut next.publisher, &request.publisher, &file_meta.publisher);
    apply_string_op(&mut next.language, &request.language, &file_meta.language);
    apply_string_op(&mut next.date, &request.date, &file_meta.date);

    match &request.subjects {
        None | Some(SubjectsOp::Keep) => {}
        Some(SubjectsOp::Clear) => {
            let empty = Vec::new();
            next.subjects = (empty != file_meta.subjects).then_some(empty);
        }
        Some(SubjectsOp::Replace { value }) => {
            let subjects = dedup_tags(split_list(value, ','));
            next.subjects = (subjects != file_meta.subjects).then_some(subjects);
        }
        Some(SubjectsOp::Add { value }) => {
            let mut subjects = effective.subjects.clone();
            let mut existing: HashSet<String> = subjects.iter().map(|s| s.to_lowercase()).collect();
            for tag in split_list(value, ',') {
                if existing.insert(tag.to_lowercase()) {
                    subjects.push(tag);
                }
            }
            next.subjects = (subjects != file_meta.subjects).then_some(subjects);
        }
        Some(SubjectsOp::Remove { value }) => {
            let remove: HashSet<String> = split_list(value, ',').into_iter().map(|s| s.to_lowercase()).collect();
            let subjects: Vec<String> = effective
                .subjects
                .into_iter()
                .filter(|s| !remove.contains(&s.to_lowercase()))
                .collect();
            next.subjects = (subjects != file_meta.subjects).then_some(subjects);
        }
    }

    let mut check = next.clone();
    check.document = None;
    if check == MetaOverride::default() {
        None
    } else {
        Some(next)
    }
}

/// Edits metadata (or restores file metadata) for several books in one atomic write.
pub async fn api_bulk_edit(State(state): State<AppState>, Json(request): Json<BulkEditRequest>) -> Response {
    if request.paths.is_empty() {
        return api_error(StatusCode::BAD_REQUEST, "empty", "No books selected");
    }
    if !has_bulk_changes(&request) {
        return api_error(StatusCode::BAD_REQUEST, "empty", "Choose at least one field to change");
    }

    let mut series_start = None;
    if !request.restore {
        if let Some(FieldOp::Set { value }) = &request.language {
            let trimmed = value.trim();
            if !trimmed.is_empty() && !valid_language(trimmed) {
                return api_error(
                    StatusCode::BAD_REQUEST,
                    "invalid_field",
                    "A language code such as es or en-GB",
                );
            }
        }
        if let Some(FieldOp::Set { value }) = &request.date {
            let trimmed = value.trim();
            if !trimmed.is_empty() && !valid_date(trimmed) {
                return api_error(
                    StatusCode::BAD_REQUEST,
                    "invalid_field",
                    "A year, or a date as YYYY-MM-DD",
                );
            }
        }
        if let Some(raw_start) = &request.series_index_start {
            if !raw_start.trim().is_empty() {
                let Some(parsed) = parse_series_start(raw_start) else {
                    return api_error(StatusCode::BAD_REQUEST, "invalid_field", "A number such as 1 or 1.5");
                };
                series_start = Some(parsed);
            }
        }
    }

    let mut resolved = Vec::new();
    let mut failed = Vec::new();
    let mut seen = HashSet::new();
    for path in &request.paths {
        let Some((rel, _)) = state.library.book_path(path) else {
            failed.push(format!("{path}: not found"));
            continue;
        };
        if !seen.insert(rel.clone()) {
            continue;
        }
        if request.restore {
            resolved.push((rel, None));
        } else if let Some(file_meta) = state.library.file_meta(&rel).await {
            resolved.push((rel, Some(file_meta)));
        } else {
            failed.push(format!("{path}: not found"));
        }
    }

    let mut updated = Vec::new();
    if !resolved.is_empty() {
        let store = state.library.store().clone();
        let _one_at_a_time = ONE_AT_A_TIME.lock().await;
        let mut updates = Vec::with_capacity(resolved.len());
        for (idx, (rel, file_meta)) in resolved.into_iter().enumerate() {
            if request.restore {
                updates.push((rel.clone(), None));
            } else {
                let file_meta = file_meta.expect("file_meta loaded for non-restore edit");
                let previous = store.get(&rel).unwrap_or_default();
                let seq = series_start.map(|start| format_series_index(start, idx));
                let merged = merge_bulk_override(&previous, &file_meta, &request, seq.as_deref());
                updates.push((rel.clone(), merged));
            }
            updated.push(rel);
        }
        if let Err(err) = store.update_batch(updates) {
            return api_error(StatusCode::INTERNAL_SERVER_ERROR, "io", &format!("Cannot save: {err}"));
        }
        state.library.invalidate();
        tracing::info!(
            "bulk {} metadata of {} book(s)",
            if request.restore { "restored" } else { "edited" },
            updated.len()
        );
    }

    let status = if updated.is_empty() && !failed.is_empty() {
        StatusCode::BAD_REQUEST
    } else {
        StatusCode::OK
    };
    (status, Json(json!({ "updated": updated, "failed": failed }))).into_response()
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

    #[test]
    fn validates_language_date_and_series_start() {
        assert!(valid_date("2024"));
        assert!(valid_date("2024-05"));
        assert!(valid_date("2024-05-12"));
        assert!(!valid_date("24"));
        assert!(!valid_date("2024-5-1"));
        assert!(!valid_date("2024/05/12"));

        assert!(valid_language("es"));
        assert!(valid_language("en-GB"));
        assert!(valid_language("zh-Hans-CN"));
        assert!(!valid_language("e"));
        assert!(!valid_language("english"));
        assert!(!valid_language("en-"));

        assert_eq!(parse_series_start("1"), Some(1.0));
        assert_eq!(parse_series_start("2.5"), Some(2.5));
        assert_eq!(parse_series_start("-1"), None);
        assert_eq!(parse_series_start("abc"), None);
        assert_eq!(format_series_index(1.0, 0), "1");
        assert_eq!(format_series_index(1.0, 2), "3");
        assert_eq!(format_series_index(1.5, 1), "2.5");
    }

    #[test]
    fn merge_preserves_untouched_fields_cover_and_document() {
        let file = BookMeta {
            title: Some("File".into()),
            authors: vec!["Orig".into()],
            publisher: Some("Pub".into()),
            subjects: vec!["Fantasy".into(), "Epic".into()],
            ..Default::default()
        };
        let previous = MetaOverride {
            title: Some("Custom Title".into()),
            cover: Some("abc.png".into()),
            document: Some("doc123".into()),
            ..Default::default()
        };
        let req = BulkEditRequest {
            series: Some(FieldOp::Set {
                value: "Mistborn".into(),
            }),
            language: Some(FieldOp::Set { value: "en".into() }),
            subjects: Some(SubjectsOp::Add {
                value: "Sci-Fi, fantasy".into(),
            }),
            ..Default::default()
        };
        let merged = merge_bulk_override(&previous, &file, &req, Some("2")).unwrap();
        assert_eq!(merged.title.as_deref(), Some("Custom Title"));
        assert_eq!(merged.cover.as_deref(), Some("abc.png"));
        assert_eq!(merged.document.as_deref(), Some("doc123"));
        assert_eq!(merged.series.as_deref(), Some("Mistborn"));
        assert_eq!(merged.series_index.as_deref(), Some("2"));
        assert_eq!(merged.language.as_deref(), Some("en"));
        assert_eq!(merged.authors, None);
        assert_eq!(merged.publisher, None);
        assert_eq!(
            merged.subjects,
            Some(vec!["Fantasy".into(), "Epic".into(), "Sci-Fi".into()])
        );
    }

    #[test]
    fn merge_subjects_remove_replace_clear_and_sparse_cleanup() {
        let file = BookMeta {
            subjects: vec!["Fantasy".into(), "Epic".into()],
            series: Some("Old".into()),
            series_index: Some("1".into()),
            ..Default::default()
        };
        let previous = MetaOverride {
            subjects: Some(vec!["Fantasy".into(), "Epic".into(), "Typo".into()]),
            document: Some("doc1".into()),
            ..Default::default()
        };
        // Removing "typo" brings subjects back to file_meta.subjects -> whole override becomes None
        let remove_req = BulkEditRequest {
            subjects: Some(SubjectsOp::Remove { value: "typo".into() }),
            ..Default::default()
        };
        assert_eq!(merge_bulk_override(&previous, &file, &remove_req, None), None);

        // Clearing series also clears series_index
        let clear_series = BulkEditRequest {
            series: Some(FieldOp::Clear),
            ..Default::default()
        };
        let cleared = merge_bulk_override(&MetaOverride::default(), &file, &clear_series, None).unwrap();
        assert_eq!(cleared.series.as_deref(), Some(""));
        assert_eq!(cleared.series_index.as_deref(), Some(""));
    }
}
