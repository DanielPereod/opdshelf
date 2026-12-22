package io.github.danielpereod.opdshelf.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.RemoveDone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.danielpereod.opdshelf.R
import io.github.danielpereod.opdshelf.data.CatalogBook
import io.github.danielpereod.opdshelf.data.LocalBook
import io.github.danielpereod.opdshelf.data.ServerFolder

/** What is being done to books or folders that asks something first; [ActionDialogs] shows it. */
class Actions(private val library: LibraryViewModel) {
    var moving by mutableStateOf<List<CatalogBook>>(emptyList())
    var renaming by mutableStateOf<CatalogBook?>(null)
    var deleting by mutableStateOf<List<CatalogBook>>(emptyList())
    var removing by mutableStateOf<LocalBook?>(null)
    /** Called once the books picked were moved or deleted. */
    var onDone: () -> Unit = {}

    /** The folder a new one is made in, "" for the top. */
    var newFolderIn by mutableStateOf<String?>(null)
    var renamingFolder by mutableStateOf<String?>(null)
    var movingFolder by mutableStateOf<String?>(null)
    var deletingFolder by mutableStateOf<String?>(null)

    fun move(books: List<CatalogBook>, onDone: () -> Unit = {}) {
        library.loadFolders()
        this.onDone = onDone
        moving = books
    }

    fun delete(books: List<CatalogBook>, onDone: () -> Unit = {}) {
        this.onDone = onDone
        deleting = books
    }

    fun moveFolder(path: String) {
        library.loadFolders()
        movingFolder = path
    }
}

/** Everything that can be done with a book of the library, for its ⋯ menu. */
@Composable
fun bookMenu(
    library: LibraryViewModel,
    actions: Actions,
    book: CatalogBook,
    local: LocalBook?,
    downloading: Boolean,
    finished: Boolean,
    readOnly: Boolean,
    openBook: (LocalBook) -> Unit,
): List<MenuAction> = listOfNotNull(
    if (downloading) MenuAction(stringResource(R.string.cancel_download), Icons.Outlined.Close) { library.cancelDownload(book.id) }
    else MenuAction(stringResource(R.string.read), Icons.AutoMirrored.Outlined.MenuBook) { library.read(book, openBook) },
    if (local == null && !downloading) MenuAction(stringResource(R.string.download), Icons.Outlined.Download) { library.download(book) } else null,
    MenuAction(stringResource(R.string.details), Icons.Outlined.Info) { library.showDetail(book) },
    MenuAction(stringResource(R.string.edit_details), Icons.Outlined.Edit) { library.showDetail(book, DetailTab.Edit) },
    if (finished) MenuAction(stringResource(R.string.mark_unfinished), Icons.Outlined.RemoveDone) { library.setFinished(listOf(book), false) }
    else MenuAction(stringResource(R.string.mark_finished), Icons.Outlined.DoneAll) { library.setFinished(listOf(book), true) },
    if (readOnly) null else MenuAction(stringResource(R.string.move_to_folder), Icons.AutoMirrored.Outlined.DriveFileMove) { actions.move(listOf(book)) },
    if (readOnly) null else MenuAction(stringResource(R.string.rename), Icons.Outlined.DriveFileRenameOutline) { actions.renaming = book },
    local?.let { MenuAction(stringResource(R.string.remove_from_device), Icons.Outlined.Delete) { actions.removing = it } },
    if (readOnly) null else MenuAction(stringResource(R.string.delete_from_server), Icons.Outlined.DeleteForever, destructive = true) { actions.delete(listOf(book)) },
)

/** What can be done with a folder; the server only deletes empty ones. */
@Composable
fun folderMenu(actions: Actions, folder: ServerFolder): List<MenuAction> = listOfNotNull(
    MenuAction(stringResource(R.string.new_folder_inside), Icons.Outlined.CreateNewFolder) { actions.newFolderIn = folder.path },
    MenuAction(stringResource(R.string.rename), Icons.Outlined.DriveFileRenameOutline) { actions.renamingFolder = folder.path },
    MenuAction(stringResource(R.string.move_to), Icons.AutoMirrored.Outlined.DriveFileMove) { actions.moveFolder(folder.path) },
    if (folder.count == 0) MenuAction(stringResource(R.string.delete_folder), Icons.Outlined.Delete, destructive = true) { actions.deletingFolder = folder.path } else null,
)

@Composable
fun ActionDialogs(library: LibraryViewModel, actions: Actions) {
    val folders by library.folders.collectAsState()

    actions.moving.takeIf { it.isNotEmpty() }?.let { books ->
        FolderPickerDialog(
            title = books.singleOrNull()?.shownTitle ?: pluralStringResource(R.plurals.book_count, books.size, books.size),
            folders = folders, current = books.map { it.folder }.distinct().singleOrNull(),
            onPick = { actions.moving = emptyList(); library.moveToFolder(books, it); actions.onDone() },
            onDismiss = { actions.moving = emptyList() },
        )
    }
    actions.renaming?.let { book ->
        // The extension stays as it is
        val name = book.fileName.substringBeforeLast('.')
        FolderNameDialog(
            title = stringResource(R.string.rename_file), initial = name, label = stringResource(R.string.file_name),
            confirm = stringResource(R.string.rename),
            onDone = { actions.renaming = null; if (it != name) library.rename(book, it) },
            onDismiss = { actions.renaming = null },
        )
    }
    actions.deleting.takeIf { it.isNotEmpty() }?.let { books ->
        ConfirmDialog(
            title = pluralStringResource(R.plurals.delete_books_title, books.size, books.size),
            text = books.singleOrNull()?.let { stringResource(R.string.delete_book_text, it.path) } ?: stringResource(R.string.delete_books_text),
            confirm = stringResource(R.string.delete),
            onConfirm = { actions.deleting = emptyList(); library.deleteFromServer(books, actions.onDone) },
            onDismiss = { actions.deleting = emptyList() },
        )
    }
    actions.removing?.let { book ->
        ConfirmDialog(
            title = stringResource(R.string.remove_title), text = stringResource(R.string.remove_text, book.title),
            confirm = stringResource(R.string.remove),
            onConfirm = { actions.removing = null; library.delete(book) }, onDismiss = { actions.removing = null },
        )
    }

    actions.newFolderIn?.let { parent ->
        NewFolderDialog(onCreate = { actions.newFolderIn = null; library.createFolder(it, parent) }, onDismiss = { actions.newFolderIn = null })
    }
    actions.renamingFolder?.let { path ->
        val name = path.substringAfterLast('/')
        FolderNameDialog(
            title = stringResource(R.string.rename_folder), initial = name, confirm = stringResource(R.string.rename),
            onDone = { actions.renamingFolder = null; if (it != name) library.renameFolder(path, it) },
            onDismiss = { actions.renamingFolder = null },
        )
    }
    actions.movingFolder?.let { path ->
        FolderPickerDialog(
            // A folder cannot go inside itself
            title = path.substringAfterLast('/'), folders = folders?.filterNot { it.path == path || it.path.startsWith("$path/") },
            current = path.substringBeforeLast('/', ""), heading = stringResource(R.string.move_folder_to),
            onPick = { actions.movingFolder = null; library.moveFolder(path, it) }, onDismiss = { actions.movingFolder = null },
        )
    }
    actions.deletingFolder?.let { path ->
        ConfirmDialog(
            title = stringResource(R.string.delete_folder_title, path.substringAfterLast('/')), text = stringResource(R.string.delete_folder_text),
            confirm = stringResource(R.string.delete),
            onConfirm = { actions.deletingFolder = null; library.deleteFolder(path) }, onDismiss = { actions.deletingFolder = null },
        )
    }
}
