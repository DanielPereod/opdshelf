package io.github.danielpereod.opdshelf.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.danielpereod.opdshelf.app
import io.github.danielpereod.opdshelf.data.Annotation
import io.github.danielpereod.opdshelf.data.Api
import io.github.danielpereod.opdshelf.data.HttpError
import io.github.danielpereod.opdshelf.data.LibraryProgress
import io.github.danielpereod.opdshelf.data.ServerClock
import io.github.danielpereod.opdshelf.data.clearedByDocument
import io.github.danielpereod.opdshelf.data.marksByDocument
import io.github.danielpereod.opdshelf.data.LocalPosition
import io.github.danielpereod.opdshelf.data.LocalStore
import io.github.danielpereod.opdshelf.data.Position
import io.github.danielpereod.opdshelf.data.Settings
import io.github.danielpereod.opdshelf.data.StartPosition
import io.github.danielpereod.opdshelf.data.chooseStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Reading positions: saved on the device first, then sent to the server by a
 * background job that waits for a connection, so reading offline just works.
 */
/** What the user sees of syncing: positions not sent yet and when it last worked. */
data class SyncStatus(
    val pending: Int = 0,
    val lastSync: Long = 0,
    val syncing: Boolean = false,
    /** The last attempt could not reach the server. */
    val failing: Boolean = false,
)

/** How long opening a book waits for the server's position, in milliseconds. */
private const val START_WAIT_MS = 4_000L

class ReadingSync(
    private val context: Context,
    private val settings: Settings,
    private val api: Api,
    private val store: LocalStore,
) {
    private val _status = MutableStateFlow(SyncStatus(pending = pendingCount(), lastSync = settings.lastSync))

    private fun pendingCount() =
        store.pending().size + store.pendingAnnotations().values.sumOf { it.size } + store.pendingMarks().size
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _dropped = MutableStateFlow(0)
    /** How many queued changes the server refused for good (and were discarded) since the app started. */
    val dropped: StateFlow<Int> = _dropped.asStateFlow()

    private val _library = MutableStateFlow<LibraryProgress?>(null)
    /** Every book's position and finished mark on the server, as last fetched; null until then. */
    val library: StateFlow<LibraryProgress?> = _library.asStateFlow()

    /**
     * Fetches every book's position and mark, and applies the marks to the books
     * on this device, so a book finished on the web or KOReader is finished here too.
     */
    suspend fun refreshLibrary(): Boolean = runCatching {
        val progress = api.libraryProgress()
        store.adoptMarks(progress.marksByDocument())
        store.adoptCleared(progress.clearedByDocument())
        store.adoptPositions(progress.books.mapNotNull { b -> b.current?.let { b.document to it } }.toMap())
        _library.value = progress
        true
    }.getOrDefault(false)

    /** Marks a book as finished or not, here at once and on the server when possible. */
    fun setFinished(id: String, finished: Boolean) {
        store.setFinished(id, finished)
        _status.update { it.copy(pending = pendingCount()) }
        schedule(0)
    }

    /** Where to open a book: the newest of this device's position and the server's. */
    suspend fun start(document: String): StartPosition {
        val local = store.position(document)
        // Waits for the server only a moment: the book opens on this device's position meanwhile
        // (a server that is down or slow must not leave the reader blank for half a minute)
        val answer = withTimeoutOrNull(START_WAIT_MS) { runCatching { api.bookProgress(document) }.getOrNull() }
            ?: return StartPosition(local?.position, local?.locator, null, store.point(document))
        answer.mark?.let { store.adoptMarks(mapOf(document to it)) }
        // Not over a point set here offline that the server does not have yet
        if (answer.point != null && !(local?.pending == true && local.position.manual)) store.savePoint(document, answer.point)
        val server = answer.current
        if (local?.pending == true) schedule()
        val start = chooseStart(local, server, settings.deviceId)
        // A position of this device not sent yet is kept and sent: the server decides which one is
        // newer (it corrects this device's clock), instead of it being dropped here
        if (start.position != null && start.position == server && local?.pending != true) {
            store.savePosition(document, LocalPosition(server, pending = false, locator = start.locator))
            store.setPercentage(document, server.percentage, server.timestamp)
        }
        return start.copy(point = store.point(document))
    }

    /** Saves a position and sends it when possible. */
    fun save(document: String, position: Position, locator: String?, now: Boolean = false) {
        val stamped = position.copy(
            device = settings.deviceName,
            deviceId = settings.deviceId,
            timestamp = System.currentTimeMillis() / 1000,
        )
        store.savePosition(document, LocalPosition(stamped, pending = true, locator = locator))
        if (stamped.manual) store.savePoint(document, stamped)
        store.setPercentage(document, stamped.percentage)
        _status.update { it.copy(pending = pendingCount()) }
        schedule(if (now) 0 else 2)
    }

    /** Saves a new or changed highlight (or a deletion) and sends it when possible. */
    fun annotate(document: String, annotation: Annotation): Annotation {
        val now = ServerClock.now()
        val before = store.annotations(document).find(annotation.id)
        // The kind always goes, so the server never keeps an older one
        val kind = annotation.kind.ifEmpty { Annotation.HIGHLIGHT }
        val stamped = annotation.copy(
            kind = kind,
            style = if (kind == Annotation.NOTE) "underscore" else annotation.style,
            updated = maxOf(now, before?.updated ?: 0),
            created = annotation.created.takeIf { it > 0 } ?: before?.created ?: now,
            device = settings.deviceName,
            deviceId = settings.deviceId,
        )
        store.updateAnnotations(document) { it.copy(pending = it.pending + (stamped.id to stamped)) }
        _status.update { it.copy(pending = pendingCount()) }
        schedule(1)
        return stamped
    }

    /** Gets a book's highlights from the server, keeping changes not sent yet. */
    suspend fun refreshAnnotations(document: String): Boolean = runCatching {
        val server = api.getAnnotations(document)
        store.updateAnnotations(document) { it.adopt(server, settings.deviceId) }
        if (store.annotations(document).pending.isNotEmpty()) schedule(0)
        true
    }.getOrDefault(false)

    /** Sends every pending position now. Returns false if some could not be sent. */
    suspend fun flush(): Boolean = flushLock.withLock {
        try {
            sendPending()
        } finally {
            // Cancelled midway (the job was stopped): not still "syncing"
            _status.update { it.copy(syncing = false) }
        }
    }

    /** One sending at a time: "Sync" while the background job is working must not send everything twice. */
    private val flushLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun sendPending(): Boolean {
        _status.update { it.copy(syncing = true) }
        var ok = true
        for ((document, batch) in store.pendingAnnotations()) {
            try {
                val answer = api.putAnnotations(document, batch)
                store.updateAnnotations(document) { it.sent(batch).adopt(answer, settings.deviceId) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: HttpError) {
                if (e.rejected) {
                    store.updateAnnotations(document) { it.sent(batch) }
                    _dropped.update { it + 1 }
                } else {
                    ok = false
                }
            } catch (e: Exception) {
                ok = false
            }
        }
        for ((document, mark) in store.pendingMarks()) {
            try {
                store.markSent(document, mark, api.putMark(document, mark))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: HttpError) {
                if (e.rejected) {
                    store.markSent(document, mark, null)
                    _dropped.update { it + 1 }
                } else {
                    ok = false
                }
            } catch (e: Exception) {
                ok = false
            }
        }
        for ((document, position) in store.pending()) {
            try {
                api.putProgress(document, position)
                store.markSent(document, position)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: HttpError) {
                // Only OPDShelf's own refusal (a bad request) is final; anything else is tried again
                if (e.rejected) {
                    store.markSent(document, position)
                    _dropped.update { it + 1 }
                } else {
                    ok = false
                }
            } catch (e: Exception) {
                ok = false
            }
        }
        // Marks made on other devices come back the same way
        if (ok) refreshLibrary()
        if (ok) settings.lastSync = System.currentTimeMillis()
        _status.value = SyncStatus(pendingCount(), settings.lastSync, syncing = false, failing = !ok)
        return ok
    }

    fun schedule(delaySeconds: Long = 2) {
        if (!settings.isConfigured) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("sync-positions", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (applicationContext.app.sync.flush()) Result.success() else Result.retry()
}
