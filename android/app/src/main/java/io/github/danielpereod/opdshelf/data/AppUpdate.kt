package io.github.danielpereod.opdshelf.data

import android.content.Context
import android.content.Intent
import kotlinx.serialization.Serializable
import java.io.File

/** What the server says of its apps at /apps/versions.json. */
@Serializable
data class AppVersions(val android: OfferedApp? = null)

/** The APK the server offers: its version code, a name to show and its package, when known. */
@Serializable
data class OfferedApp(val version: Long? = null, val name: String = "", val `package`: String? = null)

/** How long "Later" keeps the app from asking again. */
const val UPDATE_SNOOZE_MS = 3 * 24 * 60 * 60 * 1000L

/** How often the app asks the server for a new version on its own. */
const val UPDATE_CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

/**
 * Whether [offered] is a newer build of this same app. Development builds (version code 1)
 * never update, and an APK of the other package (the test app, or the real one from the test
 * app) would install as a second app instead of updating this one.
 */
fun isNewer(offered: OfferedApp?, installedCode: Long, installedPackage: String): Boolean {
    val version = offered?.version ?: return false
    if (installedCode <= 1) return false
    if (offered.`package` != null && offered.`package` != installedPackage) return false
    return version > installedCode
}

/** Whether to ask on its own, unless "Later" was pressed less than [UPDATE_SNOOZE_MS] ago. */
fun shouldAsk(snoozedAt: Long, now: Long): Boolean = snoozedAt <= 0 || now - snoozedAt !in 0 until UPDATE_SNOOZE_MS

/** Where the downloaded update waits for the installer. */
fun updateFile(context: Context): File = File(context.cacheDir, "updates/opdshelf.apk").also { it.parentFile?.mkdirs() }

/**
 * Hands the downloaded APK to the system installer, after checking it is a newer build of
 * this app. Android asks the first time to allow installing apps from OPDShelf.
 */
fun installUpdate(context: Context, apk: File): Boolean {
    val info = context.packageManager.getPackageArchiveInfo(apk.path, 0) ?: return false
    if (info.packageName != context.packageName) return false
    val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    return true
}
