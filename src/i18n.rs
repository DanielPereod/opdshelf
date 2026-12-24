//! The web panel in English or Spanish.
//!
//! Texts are written in English in the templates (`{{t "All books"}}`) and in
//! the scripts (`t('Uploading…')`), and looked up in [`SPANISH`]. The language
//! comes from the `opdshelf_lang` cookie, set from the panel, or else from the
//! browser's Accept-Language.

use axum::http::{header, HeaderMap};
use handlebars::{Context, Handlebars, Helper, HelperDef, RenderContext, RenderError, ScopedJson};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::OnceLock;

pub const COOKIE: &str = "opdshelf_lang";

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Lang {
    #[default]
    En,
    Es,
}

impl Lang {
    pub fn parse(code: &str) -> Option<Self> {
        let primary = code.trim().split(['-', '_']).next()?.to_ascii_lowercase();
        match primary.as_str() {
            "en" => Some(Self::En),
            "es" => Some(Self::Es),
            _ => None,
        }
    }

    pub fn from_headers(headers: &HeaderMap) -> Self {
        if let Some(lang) = crate::auth::cookie(headers, COOKIE).and_then(|c| Self::parse(&c)) {
            return lang;
        }
        let accept = headers
            .get(header::ACCEPT_LANGUAGE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        // The supported language the browser prefers most
        let mut wanted: Vec<(f32, Self)> = accept
            .split(',')
            .filter_map(|part| {
                let mut pieces = part.split(';');
                let lang = Self::parse(pieces.next()?)?;
                let q = pieces
                    .find_map(|p| p.trim().strip_prefix("q="))
                    .and_then(|q| q.parse().ok())
                    .unwrap_or(1.0);
                Some((q, lang))
            })
            .collect();
        wanted.sort_by(|a, b| b.0.total_cmp(&a.0));
        wanted.first().map_or(Self::En, |w| w.1)
    }

    pub fn code(self) -> &'static str {
        match self {
            Self::En => "en",
            Self::Es => "es",
        }
    }

    /// A text of the panel in this language.
    pub fn text(self, english: &str) -> String {
        match self {
            Self::En => english.to_string(),
            Self::Es => spanish()
                .get(english)
                .map_or_else(|| english.to_string(), |s| s.to_string()),
        }
    }

    /// A message built at run time, such as "Uploaded 3 book(s)", translated
    /// by matching it against the texts that have `{placeholders}`.
    pub fn message(self, message: &str) -> String {
        if self == Self::En {
            return message.to_string();
        }
        if let Some(text) = spanish().get(message) {
            return text.to_string();
        }
        for (english, translated) in SPANISH {
            if !english.contains('{') {
                continue;
            }
            if let Some(values) = match_template(english, message) {
                return fill(translated, &values);
            }
        }
        message.to_string()
    }

    /// The texts the scripts of a page need, as a JSON object.
    pub fn table(self) -> Value {
        match self {
            Self::En => json!({}),
            Self::Es => json!(spanish()),
        }
    }
}

fn spanish() -> &'static HashMap<&'static str, &'static str> {
    static TABLE: OnceLock<HashMap<&'static str, &'static str>> = OnceLock::new();
    TABLE.get_or_init(|| SPANISH.iter().copied().collect())
}

/// Replaces `{name}` with its value.
pub fn fill(text: &str, values: &[(String, String)]) -> String {
    let mut out = text.to_string();
    for (name, value) in values {
        out = out.replace(&format!("{{{name}}}"), value);
    }
    out
}

/// Matches `message` against a text with `{placeholders}` and returns their values.
fn match_template(template: &str, message: &str) -> Option<Vec<(String, String)>> {
    // Split into literal pieces and placeholder names
    let mut literals = Vec::new();
    let mut names = Vec::new();
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        let close = rest[open..].find('}')? + open;
        literals.push(&rest[..open]);
        names.push(&rest[open + 1..close]);
        rest = &rest[close + 1..];
    }
    literals.push(rest);

    let mut remaining = message.strip_prefix(literals[0])?;
    let mut values = Vec::new();
    for (i, name) in names.iter().enumerate() {
        let next = literals[i + 1];
        let end = if next.is_empty() {
            if i + 1 == names.len() {
                remaining.len()
            } else {
                return None;
            }
        } else if i + 2 == literals.len() {
            // The last literal must end the message
            remaining.strip_suffix(next).map(str::len)?
        } else {
            remaining.find(next)?
        };
        let value = &remaining[..end];
        if value.is_empty() {
            return None;
        }
        values.push((name.to_string(), value.to_string()));
        remaining = &remaining[end + next.len()..];
    }
    remaining.is_empty().then_some(values)
}

/// `{{t "English text" name=value}}`: the text in the page's language.
pub struct TranslateHelper;

impl HelperDef for TranslateHelper {
    fn call_inner<'reg: 'rc, 'rc>(
        &self,
        h: &Helper<'rc>,
        _: &'reg Handlebars<'reg>,
        ctx: &'rc Context,
        _: &mut RenderContext<'reg, 'rc>,
    ) -> Result<ScopedJson<'rc>, RenderError> {
        let english = h.param(0).and_then(|p| p.value().as_str()).unwrap_or_default();
        let lang = ctx
            .data()
            .get("lang")
            .and_then(Value::as_str)
            .and_then(Lang::parse)
            .unwrap_or_default();
        let values: Vec<(String, String)> = h
            .hash()
            .iter()
            .map(|(name, value)| {
                let text = match value.value() {
                    Value::String(s) => s.clone(),
                    Value::Null => String::new(),
                    other => other.to_string(),
                };
                (name.to_string(), text)
            })
            .collect();
        Ok(ScopedJson::Derived(Value::String(fill(&lang.text(english), &values))))
    }
}

/// English text → Spanish.
///
/// Texts with `{placeholders}` also translate messages built at run time, in
/// this order, so a specific one goes before a general one.
pub const SPANISH: &[(&str, &str)] = &[
    ("Shelves", "Estanterías"),
    ("Not found - OPDShelf", "No encontrado - OPDShelf"),
    ("This page does not exist", "Esta página no existe"),
    (
        "The book may have been moved, renamed or deleted, or the link is incomplete.",
        "Puede que el libro se haya movido, renombrado o borrado, o que el enlace esté incompleto.",
    ),
    ("Go to the library", "Ir a la biblioteca"),
    ("Go back", "Volver"),
    ("Sort by", "Ordenar por"),
    ("Select", "Seleccionar"),
    ("YYYY-MM-DD", "AAAA-MM-DD"),
    ("Read to the end", "Terminado"),
    ("Read (done)", "Leído"),
    ("Unread", "No leído"),
    ("A year, or a date as YYYY-MM-DD", "Un año, o una fecha como AAAA-MM-DD"),
    ("A language code such as es or en-GB", "Un código de idioma como es o en-GB"),
    ("Reading progress", "Lectura"),
    ("Fit the whole page", "Ver la página entera"),
    ("Fit the width", "Ajustar al ancho"),
    ("Page {page} of {total}", "Página {page} de {total}"),
    ("Folder…", "Carpeta…"),
    ("Clear search", "Borrar búsqueda"),
    ("Show all ({n})", "Ver todos ({n})"),
    ("Show {n} more", "Mostrar {n} más"),
    ("Show fewer", "Ver menos"),
    ("Theme: {name}", "Tema: {name}"),
    ("System", "Sistema"),
    ("Light", "Claro"),
    ("Dark", "Oscuro"),
    ("Mark as read", "Marcar como leído"),
    ("Mark as unread", "Marcar como no leído"),
    ("Marked as read", "Marcado como leído"),
    ("Marked as unread", "Marcado como no leído"),
    ("{n} books marked as read", "{n} libros marcados como leídos"),
    ("{n} books marked as unread", "{n} libros marcados como no leídos"),
    ("Text settings", "Ajustes del texto"),
    ("Text size", "Tamaño del texto"),
    ("Justify text", "Justificar el texto"),
    ("Font", "Fuente"),
    ("Serif", "Con serifa"),
    ("Sans", "Sin serifa"),
    ("Line spacing", "Interlineado"),
    ("Tight", "Junto"),
    ("Normal", "Normal"),
    ("Loose", "Amplio"),
    ("Margins", "Márgenes"),
    ("Narrow", "Estrechos"),
    ("Wide", "Anchos"),
    ("Book series", "Series"),
    ("Show the books of {name}", "Ver los libros de {name}"),
    ("Author", "Autor"),
    ("Newest first", "Más recientes"),
    ("Title A–Z", "Título A–Z"),
    ("Title Z–A", "Título Z–A"),
    ("Select books", "Seleccionar libros"),
    ("Skip to the books", "Saltar a los libros"),
    ("{column}, sorted {order}", "{column}, orden {order}"),
    ("descending", "descendente"),
    ("ascending", "ascendente"),
    ("Sort by {column}", "Ordenar por {column}"),
    ("Live", "En vivo"),
    ("Connecting…", "Conectando…"),
    ("Sign in again", "Entra de nuevo"),
    ("Cannot save the position", "No se puede guardar la posición"),
    ("Cannot save the bookmarks", "No se pueden guardar los marcadores"),
    ("Cannot save the highlights", "No se pueden guardar los subrayados"),
    ("Invalid path", "Ruta no válida"),
    ("no connection", "sin conexión"),
    (
        "One book could not be read just now, so positions, highlights, bookmarks and marks are not cleaned. Try again in a moment.",
        "Un libro no se ha podido leer ahora mismo, así que no se limpian posiciones, subrayados, marcadores ni marcas. Inténtalo de nuevo en un momento.",
    ),
    (
        "{n} books could not be read just now, so positions, highlights, bookmarks and marks are not cleaned. Try again in a moment.",
        "{n} libros no se han podido leer ahora mismo, así que no se limpian posiciones, subrayados, marcadores ni marcas. Inténtalo de nuevo en un momento.",
    ),
    ("The library changed on another device.", "La biblioteca ha cambiado en otro dispositivo."),
    ("Reload", "Recargar"),
    (
        "Your session has expired. Sign in again to keep your changes in sync.",
        "La sesión ha caducado. Entra de nuevo para que tus cambios sigan sincronizándose.",
    ),
    ("Refresh", "Actualizar"),
    ("Server", "Servidor"),
    ("Online", "Conectado"),
    ("Reconnecting…", "Reconectando…"),
    ("Devices", "Dispositivos"),
    ("Books with progress", "Libros con progreso"),
    ("Last activity", "Última actividad"),
    ("Every app or browser that saved a reading position", "Cada app o navegador que ha guardado una posición de lectura"),
    ("Recent activity", "Actividad reciente"),
    ("Updates live", "Se actualiza en vivo"),
    ("Connect your apps", "Conecta tus apps"),
    ("Reading apps (OPDS)", "Apps de lectura (OPDS)"),
    ("Add this catalog in KOReader, Moon+ Reader, Thorium, Panels or any OPDS app.", "Añade este catálogo en KOReader, Moon+ Reader, Thorium, Panels o cualquier app OPDS."),
    ("Copy address", "Copiar dirección"),
            ("User: {name}", "Usuario: {name}"),
        ("OPDShelf for KOReader", "OPDShelf para KOReader"),
    ("Live position sync and your library with covers, inside KOReader.", "Sincronización de la posición en vivo y tu biblioteca con portadas, dentro de KOReader."),
    ("Download the plugin", "Descargar el plugin"),
    ("Unzip it into KOReader's {folder} folder (on a Kobo, {path}).", "Descomprímelo en la carpeta {folder} de KOReader (en un Kobo, {path})."),
    ("Restart KOReader and open Tools › OPDShelf.", "Reinicia KOReader y abre Herramientas › OPDShelf."),
    (
        "It comes set up with this server and your user, and updates itself. To set it up by hand, use this address:",
        "Viene configurado con este servidor y tu usuario, y se actualiza solo. Para configurarlo a mano, usa esta dirección:",
    ),
    ("Connect with a QR code", "Conectar con un código QR"),
    ("QR code with this server and your user", "Código QR con este servidor y tu usuario"),
    (
        "In the app, tap Scan QR code on the connect screen. It includes your password, so do not share it.",
        "En la app, toca Escanear código QR en la pantalla de conexión. Incluye tu contraseña, así que no lo compartas.",
    ),
    ("Reads offline and syncs your position with every other device.", "Lee sin conexión y sincroniza tu posición con el resto de dispositivos."),
    ("Download the app", "Descargar la app"),
    ("Open the APK on the phone and allow installing apps from the browser if Android asks.", "Abre el APK en el móvil y permite instalar apps desde el navegador si Android te lo pide."),
    ("The app is downloaded from this server.", "La app se descarga desde este servidor."),
    (
        "This server is on the beta channel, so it offers the beta builds.",
        "Este servidor está en el canal beta, así que ofrece las versiones beta.",
    ),
    ("The app and the plugin are downloaded from the latest release on GitHub, so they stay up to date without updating the server.", "La app y el plugin se descargan de la última versión publicada en GitHub, así que están al día sin actualizar el servidor."),
    ("OPDShelf for Android", "OPDShelf para Android"),
    ("Use this server address when the app asks for it:", "Usa esta dirección de servidor cuando la app te la pida:"),
    ("This browser", "Este navegador"),
    ("Books read here sync with your other devices.", "Lo que leas aquí se sincroniza con tus otros dispositivos."),
    ("A book that is not in the library", "Un libro que no está en la biblioteca"),
    ("Connected now", "Conectado ahora"),
    ("Active now", "Activo ahora"),
    ("Never synced", "Nunca ha sincronizado"),
    ("Last seen {when}", "Visto por última vez {when}"),
    ("No devices yet", "Aún no hay dispositivos"),
    ("Open a book here, in KOReader or in the Android app and it will show up.", "Abre un libro aquí, en KOReader o en la app de Android y aparecerá."),
    ("Unknown device", "Dispositivo desconocido"),
    ("this browser", "este navegador"),
    ("Forget this device", "Olvidar este dispositivo"),
    ("1 book", "1 libro"),
    ("{n} books", "{n} libros"),
    ("1 position", "1 posición"),
    ("{n} positions", "{n} posiciones"),
    ("{n} connections", "{n} conexiones"),
    ("set by hand", "marcada a mano"),
    ("set a point in", "marcó un punto en"),
    ("read", "leyó"),
    ("to {pct}%", "hasta el {pct}%"),
    ("Nothing read yet.", "Todavía no se ha leído nada."),
    ("1 connected now", "1 conectado ahora"),
    ("{n} connected now", "{n} conectados ahora"),
    ("1 active in the last minutes", "1 activo en los últimos minutos"),
    ("{n} active in the last minutes", "{n} activos en los últimos minutos"),
    ("None connected now", "Ninguno conectado ahora"),
    ("{n} in progress", "{n} a medias"),
    ("No activity yet", "Sin actividad todavía"),
    ("Clocks agree", "Los relojes coinciden"),
    ("Cannot load the devices.", "No se pueden cargar los dispositivos."),
    ("Forget {device}?", "¿Olvidar {device}?"),
    ("Its saved positions are removed. Other devices keep theirs, and it shows up again if it syncs later.", "Se borran sus posiciones guardadas. Los demás dispositivos conservan las suyas, y volverá a aparecer si sincroniza más adelante."),
    ("Forget", "Olvidar"),
    ("{device} forgotten", "{device} olvidado"),
    ("Cannot forget the device: {reason}", "No se puede olvidar el dispositivo: {reason}"),
    ("This device's clock is {n} min off", "El reloj de este dispositivo va {n} min desfasado"),
    ("All books", "Todos los libros"),
    ("Reading", "Leyendo"),
    ("Finished", "Terminados"),
    ("Added this week", "Añadidos esta semana"),
    ("Missing details", "Faltan datos"),
    ("Folders", "Carpetas"),
    ("New folder", "Nueva carpeta"),
    ("Move to folder", "Mover a carpeta"),
    ("Upload books here", "Subir libros aquí"),
    ("Delete folder", "Borrar carpeta"),
    ("Name", "Nombre"),
    ("Inside", "Dentro de"),
    ("The library root", "La raíz de la biblioteca"),
    ("Create", "Crear"),
    ("Or a new folder", "O una carpeta nueva"),
    ("Folder name", "Nombre de la carpeta"),
    ("Create and move", "Crear y mover"),
    ("It is already here", "Ya está aquí"),
    ("Delete the folder {name}?", "¿Borrar la carpeta {name}?"),
    ("It is empty, so no book is lost.", "Está vacía, así que no se pierde ningún libro."),
    ("This folder is empty", "Esta carpeta está vacía"),
    ("Upload books here, or select books and use Move to folder. On a computer you can also drag them onto the folder.", "Sube libros aquí, o selecciona libros y usa Mover a carpeta. En el ordenador también puedes arrastrarlos a la carpeta."),
    ("Rename", "Renombrar"),
    ("Formats", "Formatos"),
    ("Light or dark", "Claro u oscuro"),
    ("Language", "Idioma"),
    ("Sign out", "Salir"),
    ("Search", "Buscar"),
    ("Search title, author or file", "Buscar título, autor o archivo"),
    ("View", "Vista"),
    ("List", "Lista"),
    ("Covers", "Portadas"),
    ("Upload", "Subir"),
    ("Dismiss", "Cerrar"),
    ("Folder (empty for root)", "Carpeta (vacía para la raíz)"),
    ("Destination folder", "Carpeta de destino"),
    ("Move", "Mover"),
    ("Delete", "Borrar"),
    ("Clear selection", "Quitar selección"),
    ("Continue reading", "Seguir leyendo"),
    ("See all", "Ver todos"),
    ("Select all shown books", "Seleccionar todos los libros mostrados"),
    ("Title", "Título"),
    ("Folder", "Carpeta"),
    ("Format", "Formato"),
    ("Progress", "Progreso"),
    ("Size", "Tamaño"),
    ("Added", "Añadido"),
    ("Select {title}", "Seleccionar {title}"),
    ("No author", "Sin autor"),
    ("No cover", "Sin portada"),
    ("Read", "Leer"),
    ("No books match", "Ningún libro coincide"),
    ("Try another word or shelf.", "Prueba con otra palabra o estantería."),
    ("No books yet", "Aún no hay libros"),
    ("Drop EPUB, PDF or comic files here, or use Upload.", "Suelta aquí archivos EPUB, PDF o cómics, o usa Subir."),
    ("Upload books", "Subir libros"),
    ("the library root", "la raíz de la biblioteca"),
    ("Book", "Libro"),
    ("empty for the root", "vacía para la raíz"),
    ("Choose files or drop them here", "Elige archivos o suéltalos aquí"),
    ("Cancel", "Cancelar"),
    ("Rename or move", "Renombrar o mover"),
    ("File name", "Nombre del archivo"),
    ("Save", "Guardar"),
    ("Delete this book?", "¿Borrar este libro?"),
    ("{title} will be removed from the disk. This cannot be undone.", "{title} se borrará del disco. No se puede deshacer."),
    ("The files will be removed from the disk. This cannot be undone.", "Los archivos se borrarán del disco. No se puede deshacer."),
    ("Drop to upload to {folder}", "Suelta para subir a {folder}"),
    ("Nothing in progress", "Nada a medias"),
    ("Books you start on any device show up here.", "Aquí aparecen los libros que empieces en cualquier dispositivo."),
    ("No finished books yet", "Aún no has terminado ningún libro"),
    ("Books read to the end on any device show up here.", "Aquí aparecen los libros leídos hasta el final en cualquier dispositivo."),
    ("Done", "Leído"),
    ("{pct}% on {device}, {when}", "{pct}% en {device}, {when}"),
    ("another device", "otro dispositivo"),
    ("{pct}% · {device}", "{pct}% · {device}"),
    ("Continue reading {title}", "Seguir leyendo {title}"),
    ("Statistics - OPDShelf", "Estadísticas - OPDShelf"),
    ("Statistics", "Estadísticas"),
    ("Today", "Hoy"),
    ("Streak", "Racha"),
    ("Last 30 days", "Últimos 30 días"),
    ("Finished this year", "Terminados este año"),
    ("Time read per day", "Tiempo de lectura al día"),
    ("Worked out from the positions your devices sync", "Calculado a partir de las posiciones que sincronizan tus dispositivos"),
    ("Books finished per month", "Libros terminados por mes"),
    ("Most read in the last 30 days", "Lo más leído en los últimos 30 días"),
    ("{n} min", "{n} min"),
    ("{h} h {m} min", "{h} h {m} min"),
    ("1 day", "1 día"),
    ("{n} days", "{n} días"),
    ("1 session", "1 sesión"),
    ("{n} sessions", "{n} sesiones"),
    ("Longest: {days}", "La más larga: {days}"),
    ("{time} a day on {days} read", "{time} al día en {days} de lectura"),
    ("{time} read in all", "{time} leídos en total"),
    ("Cannot load the statistics.", "No se pueden cargar las estadísticas."),
    ("Nothing read in the last 30 days.", "Nada leído en los últimos 30 días."),
    ("1 book selected", "1 libro seleccionado"),
    ("{n} books selected", "{n} libros seleccionados"),
    ("Delete 1 book?", "¿Borrar 1 libro?"),
    ("Delete {n} books?", "¿Borrar {n} libros?"),
    ("Discard your changes?", "¿Descartar los cambios?"),
    ("The changes to this book have not been saved.", "Los cambios de este libro no se han guardado."),
    ("Discard", "Descartar"),
    ("Cannot load the reading progress.", "No se puede cargar el progreso de lectura."),
    ("Not started on any device yet.", "Aún no se ha empezado en ningún dispositivo."),
    ("on {device}, {when}", "en {device}, {when}"),
    ("(this browser)", "(este navegador)"),
    ("Found on {source}", "Encontrado en {source}"),
    ("(no title)", "(sin título)"),
    ("Restore the details from the file?", "¿Recuperar los datos del archivo?"),
    ("Your changes to this book are discarded.", "Se descartan tus cambios en este libro."),
    ("Restore", "Recuperar"),
    ("Not a supported format: {files}", "Formato no admitido: {files}"),
    ("Uploading {name}…", "Subiendo {name}…"),
    ("Uploading {n} books ({size})…", "Subiendo {n} libros ({size})…"),
    ("Reading the new books…", "Leyendo los libros nuevos…"),
    ("The connection was lost.", "Se ha perdido la conexión."),
    ("Upload failed: {reason}", "No se ha podido subir: {reason}"),
    ("Copied", "Copiado"),
    ("Live: changes arrive at once", "En vivo: los cambios llegan al momento"),
    ("Contents", "Índice"),
    ("Smaller text", "Letra más pequeña"),
    ("Larger text", "Letra más grande"),
    ("Previous page", "Página anterior"),
    ("Next page", "Página siguiente"),
    ("Set as last position", "Marcar como última posición"),
    ("Loading…", "Cargando…"),
    ("This book has no table of contents.", "Este libro no tiene índice."),
    ("Last position set. Other devices will open the book here.", "Posición marcada. Los demás dispositivos abrirán el libro aquí."),
    ("Opened at the point set on {device}", "Abierto en el punto marcado en {device}"),
    ("Continuing from {device} ({pct}%)", "Continuando desde {device} ({pct}%)"),
    ("Cannot open this book: {reason}", "No se puede abrir este libro: {reason}"),
    ("the file is damaged or is not in this format", "el archivo está dañado o no tiene este formato"),
    ("Reading direction", "Sentido de lectura"),
    ("Page", "Página"),
    ("no images found", "no se han encontrado imágenes"),
    ("Continuing from {device} (page {page})", "Continuando desde {device} (página {page})"),
    ("Cannot open this comic: {reason}", "No se puede abrir este cómic: {reason}"),
    ("Zoom out", "Alejar"),
    ("Zoom in", "Acercar"),
    ("Download", "Descargar"),
    ("Cannot open this PDF: {reason}", "No se puede abrir este PDF: {reason}"),
    ("Details", "Detalles"),
    ("Edit", "Editar"),
    ("Delete book", "Borrar libro"),
    ("Close", "Cerrar"),
    ("Unknown author", "Autor desconocido"),
    ("Series", "Serie"),
    ("Publisher", "Editorial"),
    ("Date", "Fecha"),
    ("Subjects", "Temas"),
    ("File", "Archivo"),
    ("Edited in OPDShelf", "Editado en OPDShelf"),
    ("From the file", "Del archivo"),
    ("Edit details", "Editar datos"),
    ("Fills the form from Open Library or Google Books", "Rellena el formulario desde Open Library o Google Books"),
    ("Look up", "Buscar"),
    ("Fill in the form", "Rellenar el formulario"),
    ("Use this cover", "Usar esta portada"),
    ("Upload image", "Subir imagen"),
    ("Use the file's cover", "Usar la portada del archivo"),
    ("Authors", "Autores"),
    ("separate with ;", "separa con ;"),
    ("Number in series", "Número en la serie"),
    ("ISBN / identifier", "ISBN / identificador"),
    ("This is not a valid ISBN", "No es un ISBN válido"),
    ("No book found for this ISBN", "No se ha encontrado ningún libro con este ISBN"),
    (
        "Open Library and Google Books cannot be reached. Try again later.",
        "No se puede conectar con Open Library ni con Google Books. Inténtalo más tarde.",
    ),
    ("separate with ,", "separa con ,"),
    ("Description", "Descripción"),
    ("Saved by OPDShelf. The book file is not modified.", "Lo guarda OPDShelf. El archivo del libro no se modifica."),
    ("Unsaved changes", "Cambios sin guardar"),
    ("Sign in", "Entrar"),
    ("Your library, your reading positions and your devices, in one place.", "Tu biblioteca, tus posiciones de lectura y tus dispositivos, en un solo sitio."),
    ("Username", "Usuario"),
    ("Password", "Contraseña"),
    ("Show password", "Mostrar contraseña"),
    ("Caps Lock is on", "Bloq Mayús está activado"),
    ("Reading apps such as KOReader sign in with the same user and password.", "Las apps de lectura como KOReader entran con el mismo usuario y contraseña."),
    ("Signing in…", "Entrando…"),
    ("Back to the library", "Volver a la biblioteca"),
    ("Page colour", "Color de página"),
    ("Light page", "Página clara"),
    ("Gray page", "Página gris"),
    ("Dark page", "Página oscura"),
    ("Position saved on the server", "Posición guardada en el servidor"),
    ("Saving the position…", "Guardando la posición…"),
    ("Offline: the position is kept here and sent when the connection is back", "Sin conexión: la posición se guarda aquí y se envía al volver la conexión"),
    ("Synced and following other devices live", "Sincronizado y siguiendo a otros dispositivos en vivo"),
    ("Not synced: this book has no id", "Sin sincronizar: este libro no tiene identificador"),
    ("{device} set a point here", "{device} ha marcado un punto aquí"),
    ("{device} is at {pct}%", "{device} va por el {pct}%"),
    ("Go there", "Ir allí"),
    (
        "Your last point, set on {device} ({when})",
        "Tu último punto, marcado en {device} ({when})",
    ),
    ("just now", "ahora mismo"),
    ("Sign in - OPDShelf", "Entrar - OPDShelf"),
    ("Edit {title} - OPDShelf", "Editar {title} - OPDShelf"),
    ("Invalid username or password", "Usuario o contraseña incorrectos"),
    ("Uploaded {n} book(s)", "{n} libro(s) subidos"),
    ("Deleted {n} book(s)", "{n} libro(s) borrados"),
    ("Moved {n} book(s) to the library root", "{n} libro(s) movidos a la raíz de la biblioteca"),
    ("Moved {n} book(s) to {folder}", "{n} libro(s) movidos a {folder}"),
    ("Created folder {folder}", "Carpeta {folder} creada"),
    ("Deleted folder {folder}", "Carpeta {folder} borrada"),
    ("Only empty folders can be deleted", "Solo se pueden borrar carpetas vacías"),
    (
        "The books folder is read-only: books cannot be uploaded, moved, renamed or deleted",
        "La carpeta de libros es de solo lectura: no se pueden subir, mover, renombrar ni borrar libros",
    ),
    (
        "The books folder is read-only. You can read books and edit their data, but not upload, move, rename or delete files.",
        "La carpeta de libros es de solo lectura. Puedes leer los libros y editar sus datos, pero no subir, mover, renombrar ni borrar archivos.",
    ),
    ("Books added to the books folder show up here.", "Los libros que se añadan a la carpeta de libros aparecerán aquí."),
    ("Folder not found", "No se encuentra la carpeta"),
    ("Deleted {name}", "Borrado {name}"),
    ("Renamed to {path}", "Renombrado a {path}"),
    ("Book not found", "No se encuentra el libro"),
    ("Invalid folder name", "Nombre de carpeta no válido"),
    ("Invalid name", "Nombre no válido"),
    ("Rename failed: {reason}", "No se ha podido renombrar: {reason}"),
    ("Delete failed: {reason}", "No se ha podido borrar: {reason}"),
    ("Upload of {name} failed: {reason}", "No se ha podido subir {name}: {reason}"),
    ("Cannot create folder: {reason}", "No se puede crear la carpeta: {reason}"),
    ("Saved", "Guardado"),
    ("Cannot save: {reason}", "No se puede guardar: {reason}"),
    ("Cannot download the cover: {reason}", "No se puede descargar la portada: {reason}"),
    ("Cannot save the cover: {reason}", "No se puede guardar la portada: {reason}"),
    ("Cannot reset: {reason}", "No se puede recuperar: {reason}"),
    ("Restored the file's metadata", "Recuperados los datos del archivo"),
    ("Not a supported format: {list}", "Formato no admitido: {list}"),
    // Highlights and notes
    ("1 highlight", "1 subrayado"),
    ("1 highlight, with a note", "1 subrayado, con nota"),
    ("(no text)", "(sin texto)"),
    ("Add a note", "Añadir una nota"),
    ("All", "Todos"),
    ("Colour", "Color"),
    ("Copy", "Copiar"),
    ("Copy as text", "Copiar como texto"),
    ("Edit note", "Editar la nota"),
    ("Export", "Exportar"),
    ("Go to the highlight", "Ir al subrayado"),
    ("Highlight", "Subrayado"),
    ("Highlight deleted", "Subrayado borrado"),
    ("Continue on another page", "Seguir en otra página"),
    ("Turn the page and tap the word where the highlight ends", "Pasa página y toca la palabra donde acaba el subrayado"),
    ("A highlight cannot go on into another chapter", "Un subrayado no puede seguir en otro capítulo"),
    ("Highlights", "Subrayados"),
    ("Highlights and notes", "Subrayados y notas"),
    ("In book order", "En el orden del libro"),
    ("JSON file", "Archivo JSON"),
    ("Last position", "Última posición"),
    ("Markdown file", "Archivo Markdown"),
    ("New note", "Nueva nota"),
    ("No chapter", "Sin capítulo"),
    ("No highlights yet", "Aún no hay subrayados"),
    ("Note", "Nota"),
    ("Nothing matches.", "Nada coincide."),
    ("Order", "Orden"),
    ("Search highlights and notes", "Buscar en subrayados y notas"),
    ("Select text while reading, on the web, in the app or in KOReader, to highlight it or add a note. They show up here on every device.", "Selecciona texto mientras lees, en la web, en la app o en KOReader, para subrayarlo o añadir una nota. Aparecen aquí en todos los dispositivos."),
    ("Selected text", "Texto seleccionado"),
    ("This book has no id, so its highlights cannot be synced.", "Este libro no tiene identificador, así que sus subrayados no se pueden sincronizar."),
    ("Undo", "Deshacer"),
    ("With a note", "Con nota"),
    ("Write a note…", "Escribe una nota…"),
    ("p. {n}", "pág. {n}"),
    ("{n} highlights · {m} with a note", "{n} subrayados · {m} con nota"),
    ("Yellow", "Amarillo"),
    ("Orange", "Naranja"),
    ("Red", "Rojo"),
    ("Purple", "Morado"),
    ("Blue", "Azul"),
    ("Cyan", "Cian"),
    ("Green", "Verde"),
    ("Olive", "Oliva"),
    ("Gray", "Gris"),
    ("Highlights - OPDShelf", "Subrayados - OPDShelf"),
    ("Daily review", "Repaso del día"),
    ("All highlights", "Todos los subrayados"),
    ("By book", "Por libro"),
    ("Unknown book", "Libro desconocido"),
    ("Highlights of this book", "Subrayados de este libro"),
    ("Show more", "Ver más"),
    ("Cannot load the highlights.", "No se pueden cargar los subrayados."),
    ("A few highlights to read again, different every day", "Unos pocos subrayados para releer, distintos cada día"),
    ("{n} highlights", "{n} subrayados"),
    ("{m} with a note", "{m} con nota"),
    // Notes on their own, in Markdown
    ("1 note", "1 nota"),
    ("{n} notes", "{n} notas"),
    ("Notes", "Notas"),
    ("On", "Sobre"),
    ("New highlight", "Nuevo subrayado"),
    ("Highlight the words", "Subrayar el texto"),
    ("Go to the note", "Ir a la nota"),
    ("Note deleted", "Nota borrada"),
    ("Delete note", "Borrar la nota"),
    ("Delete highlight", "Borrar el subrayado"),
    ("Write a note… Type / for headings, lists and more", "Escribe una nota… Pulsa / para títulos, listas y más"),
    ("Write the note, or tick \"Highlight the words\"", "Escribe la nota, o marca «Subrayar el texto»"),
    ("Blocks", "Bloques"),
    ("Ctrl+Enter to save", "Ctrl+Intro para guardar"),
    ("⌘+Enter to save", "⌘+Intro para guardar"),
    ("Show all the text", "Ver todo el texto"),
    ("Format", "Formato"),
    ("Text", "Texto"),
    ("Heading 1", "Título 1"),
    ("Heading 2", "Título 2"),
    ("Heading 3", "Título 3"),
    ("Bulleted list", "Lista con viñetas"),
    ("Numbered list", "Lista numerada"),
    ("To-do list", "Lista de tareas"),
    ("Quote", "Cita"),
    ("Code", "Código"),
    ("Divider", "Separador"),
    ("Bold", "Negrita"),
    ("Italics", "Cursiva"),
    ("Strikethrough", "Tachado"),
    ("Link", "Enlace"),
    // OPDS catalog
    ("Recently added", "Añadidos recientemente"),
    ("All books by title", "Todos los libros por título"),
    ("{n} books, newest first", "{n} libros, los más nuevos primero"),
    ("{n} books, A-Z", "{n} libros, de la A a la Z"),
    ("{n} folders", "{n} carpetas"),
    ("{n} authors", "{n} autores"),
    ("{n} series", "{n} series"),
    ("Books you have started, last read first", "Libros empezados, el último leído primero"),
    ("Random books", "Libros al azar"),
    ("A different selection each time", "Una selección distinta cada vez"),
    ("Search: {terms}", "Buscar: {terms}"),
    ("Reading status", "Estado de lectura"),
    ("Not started", "Sin empezar"),
    // Maintenance tab of the settings
    ("Maintenance", "Mantenimiento"),
    ("Possible duplicates", "Posibles duplicados"),
    ("Show dismissed again", "Volver a mostrar los descartados"),
    (
        "Books with the same file, or with the same title and authors. Deleting a book removes its file from the books folder.",
        "Libros con el mismo archivo, o con el mismo título y autores. Borrar un libro quita su archivo de la carpeta de libros.",
    ),
    ("Same file", "Mismo archivo"),
    ("Edited", "Editado"),
    ("Same title and authors", "Mismo título y autores"),
    ("Keep all", "Conservar todos"),
    ("No duplicates found", "No hay duplicados"),
    ("Data of deleted books", "Datos de libros borrados"),
    (
        "Saved data of books that are no longer in the library. Positions and highlights of a book you read in KOReader from somewhere else also count here.",
        "Datos guardados de libros que ya no están en la biblioteca. También cuentan aquí las posiciones y subrayados de un libro que leíste en KOReader desde otro sitio.",
    ),
    (
        "The library is empty: nothing can be cleaned until the books folder is back.",
        "La biblioteca está vacía: no se puede limpiar nada hasta que vuelva la carpeta de libros.",
    ),
    ("Edited details", "Datos editados"),
    ("Uploaded covers", "Portadas subidas"),
    ("Reading positions", "Posiciones de lectura"),
    ("Highlights and notes", "Subrayados y notas"),
    ("Read marks", "Marcas de leído"),
    ("Clean", "Limpiar"),
    ("Clean all", "Limpiar todo"),
    ("Marked as not duplicates", "Marcados como no duplicados"),
    ("Cannot save: {reason}", "No se ha podido guardar: {reason}"),
    ("Nothing to clean", "No hay nada que limpiar"),
    ("The library is empty: nothing was cleaned", "La biblioteca está vacía: no se ha limpiado nada"),
    ("Removed {n} entries", "Quitadas {n} entradas"),
    ("Cannot clean: {reason}", "No se ha podido limpiar: {reason}"),
    // Settings
    ("Settings", "Ajustes"),
    ("Settings - OPDShelf", "Ajustes - OPDShelf"),
    ("General", "General"),
    ("Apps and connections", "Apps y conexiones"),
    ("About", "Acerca de"),
    ("Appearance", "Apariencia"),
    ("Theme", "Tema"),
    (
        "System follows the light or dark mode of this device. Saved in this browser.",
        "Sistema sigue el modo claro u oscuro de este dispositivo. Se guarda en este navegador.",
    ),
    (
        "The language of the panel and the web reader. Saved in this browser.",
        "El idioma del panel y del lector web. Se guarda en este navegador.",
    ),
    ("Account", "Cuenta"),
    (
        "Signed in. Reading apps use the same user and password.",
        "Sesión iniciada. Las apps de lectura usan el mismo usuario y contraseña.",
    ),
    ("No sign-in", "Sin inicio de sesión"),
    (
        "The panel is open to anyone who can reach this server, because no username and password are set. To ask for them, set {user} and {password} and restart the server.",
        "El panel está abierto a cualquiera que llegue a este servidor, porque no hay usuario ni contraseña. Para pedirlos, define {user} y {password} y reinicia el servidor.",
    ),
    (
        "Open a book with Read and its position is saved on the server, like in the apps.",
        "Abre un libro con Leer y su posición se guarda en el servidor, como en las apps.",
    ),
    ("This server", "Este servidor"),
    ("Version {version}", "Versión {version}"),
    ("Version", "Versión"),
    ("Release channel", "Canal de versiones"),
    ("Stable", "Estable"),
    ("Beta", "Beta"),
    ("Books", "Libros"),
    ("Books folder", "Carpeta de libros"),
    ("Data folder", "Carpeta de datos"),
    ("Folder watching", "Vigilancia de la carpeta"),
    (
        "On: changes show up at once, with a full scan every {n} min",
        "Activada: los cambios aparecen al momento, con una revisión completa cada {n} min",
    ),
    (
        "Off: the books folder is read again when the library is opened (a slow share is not read more often than every few seconds) and every {n} min",
        "Desactivada: la carpeta de libros se vuelve a leer al abrir la biblioteca (una carpeta de red lenta no se lee más a menudo que cada pocos segundos) y cada {n} min",
    ),
    ("Project on GitHub", "Proyecto en GitHub"),
    ("Documentation", "Documentación"),
    ("Cannot load the maintenance data.", "No se pueden cargar los datos de mantenimiento."),
    ("Connect another device", "Conectar otro dispositivo"),
    ("Settings › Apps and connections", "Ajustes › Apps y conexiones"),
    ("1 group", "1 grupo"),
    ("{n} groups", "{n} grupos"),
    // After "Removed {n} entries", which it would also match
    ("1 entry", "1 entrada"),
    ("{n} entries", "{n} entradas"),
    ("Show the details of this book", "Ver los datos de este libro"),
    (
        "{file} is removed from the books folder. This cannot be undone.",
        "{file} se quita de la carpeta de libros. No se puede deshacer.",
    ),
    ("Remove this data?", "¿Quitar estos datos?"),
    (
        "The saved data of books that are no longer in the library is removed. This cannot be undone.",
        "Se quitan los datos guardados de libros que ya no están en la biblioteca. No se puede deshacer.",
    ),
    // Sidebar and library
    ("Activity", "Actividad"),
    ("Devices - OPDShelf", "Dispositivos - OPDShelf"),
    ("Every book is started", "Todos los libros están empezados"),
    (
        "Books that no device has opened yet show up here.",
        "Aquí aparecen los libros que aún no se han abierto en ningún dispositivo.",
    ),
    ("Identifier", "Identificador"),
    ("Metadata", "Datos"),
    // Menus of actions, folders, moves and the keyboard
    ("Moved folder to {folder}", "Carpeta movida a {folder}"),
    ("{path} already exists", "{path} ya existe"),
    ("A folder cannot be moved into itself", "Una carpeta no se puede mover dentro de sí misma"),
    ("Cannot move the folder: {reason}", "No se ha podido mover la carpeta: {reason}"),
    ("Cannot delete the folder: {reason}", "No se ha podido borrar la carpeta: {reason}"),
    ("Cannot move: {reason}", "No se ha podido mover: {reason}"),
    ("Cannot undo: {reason}", "No se ha podido deshacer: {reason}"),
    ("Not moved: {reason}", "Sin mover: {reason}"),
    ("Change undone", "Cambio deshecho"),
    ("Moved the folder {name} to {folder}", "Carpeta {name} movida a {folder}"),
    ("Moved {n} books to {folder}", "{n} libros movidos a {folder}"),
    ("Moved {title} to {folder}", "«{title}» movido a {folder}"),
    ("Folder renamed to {name}", "Carpeta renombrada a {name}"),
    ("A name cannot have slashes in it, or start with a dot.", "Un nombre no puede llevar barras ni empezar por un punto."),
    ("Type a name.", "Escribe un nombre."),
    ("There is already one with that name there.", "Ya hay uno con ese nombre ahí."),
    ("It is no longer there. Reload the page.", "Ya no está ahí. Vuelve a cargar la página."),
    ("This book cannot be read in the browser.", "Este libro no se puede leer en el navegador."),
    ("More actions", "Más acciones"),
    ("More actions for {title}", "Más acciones de {title}"),
    ("Folder actions", "Acciones de la carpeta"),
    ("Actions of the folder {name}", "Acciones de la carpeta {name}"),
    ("Folder {name}", "Carpeta {name}"),
    ("Open", "Abrir"),
    ("Upload here…", "Subir aquí…"),
    ("New subfolder…", "Nueva subcarpeta…"),
    ("Rename…", "Renombrar…"),
    ("Move to…", "Mover a…"),
    ("Move to folder…", "Mover a carpeta…"),
    ("Delete…", "Borrar…"),
    ("Rename folder", "Renombrar carpeta"),
    ("Hide the subfolders of {name}", "Ocultar las subcarpetas de {name}"),
    ("Show the subfolders of {name}", "Mostrar las subcarpetas de {name}"),
    ("It holds 1 book: move or delete it first", "Tiene 1 libro: muévelo o bórralo antes"),
    ("It holds {n} books: move or delete them first", "Tiene {n} libros: muévelos o bórralos antes"),
    ("It has no books, only an empty subfolder, which is deleted too.", "No tiene libros, solo una subcarpeta vacía, que también se borra."),
    ("It has no books, only {n} empty subfolders, which are deleted too.", "No tiene libros, solo {n} subcarpetas vacías, que también se borran."),
    ("Its book keeps its details, cover and reading progress.", "Su libro conserva sus datos, su portada y su progreso de lectura."),
    ("Its {n} books keep their details, covers and reading progress.", "Sus {n} libros conservan sus datos, portadas y progreso de lectura."),
    ("Keyboard", "Teclado"),
    ("Keyboard shortcuts", "Atajos de teclado"),
    ("Show shortcuts", "Ver los atajos"),
    ("Move around the library, select books and act on them without the mouse. Press ? anywhere to see them.", "Recorre la biblioteca, selecciona libros y actúa sobre ellos sin el ratón. Pulsa ? en cualquier sitio para verlos."),
    ("In the list of books. They do nothing while you type in a field.", "En la lista de libros. No hacen nada mientras escribes en un campo."),
    ("Move between books (also ← → with covers)", "Moverse entre libros (también ← → con portadas)"),
    ("First or last book", "Primer o último libro"),
    ("Show the details", "Ver los detalles"),
    ("Select or unselect", "Seleccionar o quitar la selección"),
    ("Select every book in between", "Seleccionar todos los libros intermedios"),
    ("Select or unselect without opening", "Seleccionar o quitar la selección sin abrir"),
    ("Select every book shown", "Seleccionar todos los libros mostrados"),
    ("Delete the book or the selection", "Borrar el libro o la selección"),
    ("Actions of the book, like a right click", "Acciones del libro, como con el botón derecho"),
    ("Clear the selection or close the panel", "Quitar la selección o cerrar el panel"),
    ("Show these shortcuts", "Ver estos atajos"),
    ("click", "clic"),
    ("Home", "Inicio"),
    ("End", "Fin"),
    ("Enter", "Intro"),
    ("Space", "Espacio"),
    ("Del", "Supr"),
    ("Each book is uploaded on its own, and you can keep using the panel meanwhile.", "Cada libro se sube por separado, y mientras tanto puedes seguir usando el panel."),
    ("Hide the list", "Ocultar la lista"),
    ("Show the list", "Mostrar la lista"),
    ("Cannot delete: {reason}", "No se puede borrar: {reason}"),
    ("Deleted {n} books", "Borrados {n} libros"),
    ("Deleted {title}", "Borrado {title}"),
    ("Not deleted: {reason}", "Sin borrar: {reason}"),
    ("Not a supported format", "No es un formato admitido"),
    ("Waiting", "En espera"),
    ("Reading the new book…", "Leyendo el libro nuevo…"),
    ("Uploaded", "Subido"),
    ("Failed: {reason}", "Error: {reason}"),
    ("Uploading {n} of {total}…", "Subiendo {n} de {total}…"),
    ("1 book uploaded, {m} failed", "1 libro subido, {m} con error"),
    ("{n} books uploaded, {m} failed", "{n} libros subidos, {m} con error"),
    ("1 book uploaded", "1 libro subido"),
    ("{n} books uploaded", "{n} libros subidos"),
    ("Larger than the upload limit", "Supera el límite de subida"),
    ("Cancelled", "Cancelado"),
    ("Uploaded {n} books to {folder}", "Subidos {n} libros a {folder}"),
    ("Uploaded {title}", "Subido {title}"),
    ("Contents and bookmarks", "Índice y marcadores"),
    ("Bookmarks", "Marcadores"),
    ("Search in the book", "Buscar en el libro"),
    ("Chapter {n}", "Capítulo {n}"),
    ("Page {n}", "Página {n}"),
    ("Period", "Periodo"),
    ("7 days", "7 días"),
    ("30 days", "30 días"),
    ("12 months", "12 meses"),
    ("All time", "Siempre"),
    ("Books finished", "Libros terminados"),
    ("No reading yet", "Aún no hay lectura"),
    ("Statistics are worked out from the positions your devices sync. Read a book in the web reader, the Android app or KOReader and the time shows up here.", "Las estadísticas salen de las posiciones que sincronizan tus dispositivos. Lee un libro en el lector web, la app de Android o KOReader y el tiempo aparecerá aquí."),
    ("{h} h", "{h} h"),
    ("Last 7 days", "Últimos 7 días"),
    ("Last 12 months", "Últimos 12 meses"),
    ("Most read in the last 7 days", "Lo más leído en los últimos 7 días"),
    ("Most read in the last 12 months", "Lo más leído en los últimos 12 meses"),
    ("Most read of all time", "Lo más leído de siempre"),
    ("in the last 7 days", "en los últimos 7 días"),
    ("in the last 30 days", "en los últimos 30 días"),
    ("in the last 12 months", "en los últimos 12 meses"),
    ("in all", "en total"),
    ("Nothing read in the last 7 days.", "Nada leído en los últimos 7 días."),
    ("Nothing read in the last 12 months.", "Nada leído en los últimos 12 meses."),
    ("Read {title}", "Leer {title}"),
    ("Time read per month", "Tiempo leído por mes"),
    ("Time read per year", "Tiempo leído por año"),
    ("nothing read", "nada leído"),
    ("Type a word or a phrase and press Enter. Accents and capitals do not matter.", "Escribe una palabra o una frase y pulsa Intro. Da igual las tildes y las mayúsculas."),
    ("Searching… {n} of {total}", "Buscando… {n} de {total}"),
    ("No matches", "Sin resultados"),
    ("Nothing in this book matches “{query}”.", "Nada en este libro coincide con «{query}»."),
    ("The first {n} matches", "Los primeros {n} resultados"),
    ("1 match", "1 resultado"),
    ("{n} matches", "{n} resultados"),
    ("Remove the bookmark of this page", "Quitar el marcador de esta página"),
    ("Bookmark this page", "Marcar esta página"),
    ("No bookmarks yet", "Aún no hay marcadores"),
    ("Use the bookmark button at the top to keep a page and come back to it later.", "Usa el botón de marcador de arriba para guardar una página y volver a ella más tarde."),
    ("Delete the bookmark", "Borrar el marcador"),
    ("Bookmark removed", "Marcador quitado"),
    ("Page bookmarked", "Página marcada"),
    // API keys
    ("API keys", "Llaves de API"),
    ("Read-only access for other apps", "Acceso de solo lectura para otras apps"),
    ("A connector, such as a notes app, can read your library catalog, reading statistics, highlights, reading positions and covers with a key instead of your password. A key can only read, and keeps working until you revoke it.", "Un conector, como una app de notas, puede leer tu catálogo, estadísticas de lectura, subrayados, posiciones de lectura y portadas con una llave en lugar de tu contraseña. Una llave solo puede leer y sigue funcionando hasta que la revoques."),
    ("Sign-in is off, so the API is open to anyone who can reach this server, with or without a key.", "El inicio de sesión está desactivado, así que la API está abierta a cualquiera que llegue a este servidor, con llave o sin ella."),
    ("Name, for example Notes app", "Nombre, por ejemplo App de notas"),
    ("Name of the key", "Nombre de la llave"),
    ("Create key", "Crear llave"),
    ("Copy the key now: it will not be shown again.", "Copia la llave ahora: no se volverá a mostrar."),
    ("Copy key", "Copiar llave"),
    ("Send it in the {header} header.", "Envíala en la cabecera {header}."),
    ("No API keys yet.", "Todavía no hay llaves de API."),
    ("Created {when}", "Creada {when}"),
    ("Last used {when}", "Último uso {when}"),
    ("Never used", "Sin usar todavía"),
    ("Revoke", "Revocar"),
    ("Revoke the key “{name}”?", "¿Revocar la llave «{name}»?"),
    ("Apps that use it stop reading at once. This cannot be undone.", "Las apps que la usan dejarán de leer al momento. No se puede deshacer."),
    ("Key revoked", "Llave revocada"),
    ("Cannot revoke the key: {reason}", "No se puede revocar la llave: {reason}"),
    ("Cannot create the key: {reason}", "No se puede crear la llave: {reason}"),
    ("Give the key a name", "Ponle un nombre a la llave"),
    ("Cannot save the API keys", "No se pueden guardar las llaves de API"),
    ("There is no such key", "Esa llave no existe"),
    ("Invalid CSRF token", "Token CSRF no válido"),
    ("This API key is not valid: it may have been revoked", "Esta llave de API no es válida: puede que se haya revocado"),
    ("API keys can only read the library catalog, reading statistics, highlights, reading positions, covers and book details", "Las llaves de API solo pueden leer el catálogo, las estadísticas de lectura, los subrayados, las posiciones de lectura, las portadas y los datos de los libros"),
    // Articles saved from a web address
    ("Articles", "Artículos"),
    ("{n} articles, newest first", "{n} artículos, los más nuevos primero"),
    ("Save article", "Guardar artículo"),
    ("Save an article", "Guardar un artículo"),
    ("Paste the address of a web page. Its text and pictures are kept, without menus or ads, and saved as an EPUB you can read here, in KOReader or in the app.", "Pega la dirección de una página web. Se guardan su texto y sus imágenes, sin menús ni anuncios, como un EPUB que puedes leer aquí, en KOReader o en la app."),
    ("Web address", "Dirección web"),
    ("Saving…", "Guardando…"),
    ("Saved {title}", "Guardado: {title}"),
    ("Already saved: {title}", "Ya estaba guardado: {title}"),
    ("No articles yet", "Aún no hay artículos"),
    ("Save a web page with Save article, or share it from the Android app.", "Guarda una página web con Guardar artículo, o compártela desde la app de Android."),
    ("That is not a web address", "Eso no es una dirección web"),
    ("The page could not be downloaded. Check the address, or try again later.", "No se pudo descargar la página. Revisa la dirección o vuelve a intentarlo más tarde."),
    ("That address is not a web page", "Esa dirección no es una página web"),
    ("No article was found on that page", "No se encontró ningún artículo en esa página"),
    ("The article could not be saved", "No se pudo guardar el artículo"),
    // Bulk metadata edit
    ("Edit metadata", "Editar metadatos"),
    ("Edit metadata…", "Editar metadatos…"),
    ("Keep unchanged", "Sin cambios"),
    ("Set value", "Establecer valor"),
    ("Clear value", "Borrar valor"),
    ("Add tags", "Añadir etiquetas"),
    ("Remove tags", "Quitar etiquetas"),
    ("Replace tags", "Reemplazar etiquetas"),
    ("Number sequentially in list order", "Numerar en orden de la lista"),
    ("Start at", "Empezar en"),
    ("A number such as 1 or 1.5", "Un número como 1 o 1.5"),
    ("Choose at least one field to change", "Elige al menos un campo para cambiar"),
    ("No books selected", "No hay libros seleccionados"),
    ("Restore the details from the files?", "¿Restaurar los datos de los archivos?"),
    ("Your changes to these {n} books are discarded.", "Se descartarán tus cambios en estos {n} libros."),
    ("Updated 1 book", "1 libro actualizado"),
    ("Updated {n} books", "{n} libros actualizados"),
    ("Restored 1 book", "1 libro restaurado"),
    ("Restored {n} books", "{n} libros restaurados"),
    ("Not updated: {reason}", "No actualizados: {reason}"),
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_the_language_the_browser_prefers() {
        let mut headers = HeaderMap::new();
        assert_eq!(Lang::from_headers(&headers), Lang::En);
        headers.insert(header::ACCEPT_LANGUAGE, "es-ES,es;q=0.9,en;q=0.8".parse().unwrap());
        assert_eq!(Lang::from_headers(&headers), Lang::Es);
        headers.insert(header::ACCEPT_LANGUAGE, "fr-FR,en;q=0.5,es;q=0.4".parse().unwrap());
        assert_eq!(Lang::from_headers(&headers), Lang::En);
        headers.insert(header::COOKIE, "opdshelf_lang=es".parse().unwrap());
        assert_eq!(Lang::from_headers(&headers), Lang::Es);
    }

    #[test]
    fn translates_messages_with_values() {
        assert_eq!(
            match_template("Moved {n} book(s) to {folder}", "Moved 3 book(s) to Comics/Saga"),
            Some(vec![("n".into(), "3".into()), ("folder".into(), "Comics/Saga".into())])
        );
        assert_eq!(match_template("Deleted {name}", "Uploaded x"), None);
        assert_eq!(Lang::Es.message("Uploaded 2 book(s)"), "2 libro(s) subidos");
        assert_eq!(Lang::Es.message("Something else"), "Something else");
        assert_eq!(Lang::En.message("Uploaded 2 book(s)"), "Uploaded 2 book(s)");
        assert_eq!(Lang::Es.message("Removed 3 entries"), "Quitadas 3 entradas");
    }

    /// Every text used by the templates and scripts has its Spanish version.
    #[test]
    fn every_text_is_translated() {
        let mut missing = Vec::new();
        let mut files: Vec<std::path::PathBuf> = Vec::new();
        for dir in ["views", "views/layouts", "static/reader", "static/app"] {
            for entry in std::fs::read_dir(dir).unwrap() {
                let path = entry.unwrap().path();
                if matches!(path.extension().and_then(|e| e.to_str()), Some("hbs" | "js")) {
                    files.push(path);
                }
            }
        }
        for path in files {
            let source = std::fs::read_to_string(&path).unwrap();
            for key in texts(&source) {
                if !spanish().contains_key(key.as_str()) {
                    missing.push(format!("{}: {key}", path.display()));
                }
            }
        }
        assert!(missing.is_empty(), "untranslated:\n{}", missing.join("\n"));
    }

    /// `{{t "…"}}` in templates and `t('…')` / t("…") / t(`…`) in scripts.
    fn texts(source: &str) -> Vec<String> {
        let mut found = Vec::new();
        for opener in ["{{t \"", "t('", "t(\"", "t(`"] {
            let quote = opener.chars().last().unwrap();
            let mut rest = source;
            while let Some(at) = rest.find(opener) {
                let before = rest[..at].chars().last();
                rest = &rest[at + opener.len()..];
                // Skip names that only end in t, such as `split('`
                if opener != "{{t \"" && before.is_some_and(|c| c.is_alphanumeric() || c == '_' || c == '.') {
                    continue;
                }
                if let Some(end) = rest.find(quote) {
                    found.push(rest[..end].to_string());
                }
            }
        }
        found
    }
}
