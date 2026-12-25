package dev.quickapk.receiver

import android.content.Context
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONObject

data class AppUpdateInfo(val versionCode: Long, val versionName: String, val apkUrl: String)

enum class UpdateStep { IDLE, CHECKING, UP_TO_DATE, OFFLINE, CHECK_FAILED, DOWNLOADING, READY, FAILED }

data class AppUpdateState(
    val available: AppUpdateInfo? = null,
    val step: UpdateStep = UpdateStep.IDLE,
    val percent: Int = 0,
    /** "Later" hides the notice for this version; the App updates card still offers it. */
    val dismissedCode: Long = 0,
    /** Completely downloaded and checked, set while [step] is READY. */
    val apk: File? = null,
) {
    val busy get() = step == UpdateStep.CHECKING || step == UpdateStep.DOWNLOADING
    val showNotice get() = available != null && available.versionCode != dismissedCode
}

/** The project page answered, but not with a usable update, so the connection is not to blame. */
internal class BadResponseException(message: String) : IOException(message)

/**
 * Finds a newer QuickAPK on the project page and downloads it; [MainActivity] opens the installer.
 * Android itself refuses an APK signed with a different key than the installed app.
 */
object AppUpdater {
    // Published from main by .github/workflows/build-android-apk.yml
    private const val PAGE_URL = "https://nikarmo.github.io/Quick-Share/"
    private const val CHECK_GAP_MS = 60_000L
    private const val KEY_DISMISSED = "dismissed_update"
    private val APK_NAME = Regex("""QuickAPK-\d+\.apk""")

    private val worker = Executors.newSingleThreadExecutor()
    private var lastCheckMs: Long? = null

    @Volatile
    var state = AppUpdateState()
        private set

    /** Checks whenever the app is opened, at most once a minute. */
    fun onAppOpened(context: Context) {
        val last = lastCheckMs
        if (last == null || SystemClock.elapsedRealtime() - last > CHECK_GAP_MS) check(context)
    }

    fun check(context: Context) {
        val app = context.applicationContext
        if (!begin(UpdateStep.CHECKING)) return
        lastCheckMs = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                val found = fetchNewer(app)
                set(
                    AppUpdateState(
                        available = found,
                        step = if (found == null) UpdateStep.UP_TO_DATE else UpdateStep.IDLE,
                        dismissedCode = TransferHub.prefs(app).getLong(KEY_DISMISSED, 0),
                    )
                )
            } catch (e: Exception) {
                // An update found earlier can still be installed
                set(state.copy(step = failedStep(e)))
            }
        }
    }

    fun download(context: Context) {
        val app = context.applicationContext
        if (!begin(UpdateStep.DOWNLOADING)) return
        worker.execute {
            try {
                // Asked again: a newer build replaces the previous file on the page
                val info = fetchNewer(app)
                if (info == null) {
                    set(state.copy(available = null, step = UpdateStep.UP_TO_DATE))
                    return@execute
                }
                set(state.copy(available = info))
                val dir = File(app.cacheDir, "updates")
                val apk = File(dir, "QuickAPK-${info.versionCode}.apk")
                // A file under its final name is complete, e.g. from before the permission was granted
                if (!apk.exists()) {
                    dir.listFiles()?.forEach { it.delete() }
                    downloadTo(info.apkUrl, apk) { set(state.copy(percent = it)) }
                }
                if (!isExpected(app, apk, info)) {
                    apk.delete()
                    throw IOException("Unexpected APK")
                }
                set(state.copy(step = UpdateStep.READY, apk = apk))
            } catch (_: Exception) {
                set(state.copy(step = UpdateStep.FAILED))
            }
        }
    }

    fun dismiss(context: Context) {
        val code = state.available?.versionCode ?: return
        TransferHub.prefs(context).edit().putLong(KEY_DISMISSED, code).apply()
        set(state.copy(dismissedCode = code))
    }

    internal fun set(new: AppUpdateState) {
        state = new
        TransferHub.notifyUpdateStateChanged()
    }

    /** False when a check or download is already running. */
    @Synchronized
    private fun begin(step: UpdateStep): Boolean {
        if (state.busy) return false
        set(state.copy(step = step, percent = 0, apk = null))
        return true
    }

    internal fun failedStep(e: Exception): UpdateStep =
        if (e is IOException && e !is BadResponseException) UpdateStep.OFFLINE else UpdateStep.CHECK_FAILED

    private fun fetchNewer(app: Context): AppUpdateInfo? {
        val conn = open("${PAGE_URL}version.json")
        val json = try {
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
        val installed = PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))
        return newerThan(installed, json.getLong("versionCode"), json.getString("versionName"), json.getString("apk"))
    }

    /** The published build when it is newer, null when up to date. */
    internal fun newerThan(installedCode: Long, code: Long, name: String, apk: String): AppUpdateInfo? {
        if (!APK_NAME.matches(apk)) throw BadResponseException("Unexpected file name")
        return if (code > installedCode) AppUpdateInfo(code, name, PAGE_URL + apk) else null
    }

    internal fun downloadTo(url: String, target: File, onPercent: (Int) -> Unit) {
        val dir = target.parentFile ?: throw IOException("No folder")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create folder")
        val part = File(dir, "download.part")
        val conn = open(url)
        try {
            var lastPercent = 0
            ApkStore.saveBody(conn, part) { received, total ->
                val percent = if (total > 0) (received * 100 / total).toInt() else 0
                if (percent != lastPercent) {
                    lastPercent = percent
                    onPercent(percent)
                }
            }
            if (!part.renameTo(target)) throw IOException("Cannot save the file")
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.useCaches = false
        val status = conn.responseCode
        if (status != 200) {
            conn.disconnect()
            throw BadResponseException("HTTP $status")
        }
        return conn
    }

    private fun isExpected(app: Context, apk: File, info: AppUpdateInfo): Boolean {
        val found = app.packageManager.getPackageArchiveInfo(apk.path, 0) ?: return false
        return found.packageName == app.packageName &&
            PackageInfoCompat.getLongVersionCode(found) == info.versionCode
    }
}
