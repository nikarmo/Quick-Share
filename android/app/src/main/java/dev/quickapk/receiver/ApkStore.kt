package dev.quickapk.receiver

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class SavedApk(
    val file: File,
    val displayName: String,
    val isApk: Boolean,
    val mimeType: String,
    val extensionBadge: String,
    val sizeBytes: Long,
    val receivedAt: Long,
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val sha256: String,
)

object ApkStore {

    private fun storageDir(context: Context): File =
        File(context.filesDir, "received_apks").apply { mkdirs() }

    private var staleIncomingCleared = false
    private var lastStamp = 0L

    /** Unfinished transfers live here, so they never show up in [listSaved]. */
    @Synchronized
    private fun incomingDir(context: Context): File {
        val dir = File(context.filesDir, "incoming").apply { mkdirs() }
        if (!staleIncomingCleared) {
            // First use in this process: anything here was cut off when the app was last killed.
            staleIncomingCleared = true
            dir.listFiles()?.forEach { it.delete() }
        }
        return dir
    }

    @Synchronized
    private fun nextStamp(): Long {
        lastStamp = maxOf(System.currentTimeMillis(), lastStamp + 1)
        return lastStamp
    }

    /** Creates the target for a transfer. Call [commitIncoming] once every byte has arrived. */
    fun createIncomingFile(context: Context, rawName: String): File {
        val cleaned = rawName.trim().ifBlank { "received_file" }
        val safeName = cleaned.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(incomingDir(context), "${nextStamp()}_$safeName")
    }

    /** Publishes a completely received file. */
    fun commitIncoming(context: Context, incoming: File): SavedApk {
        val target = File(storageDir(context), incoming.name)
        if (!incoming.renameTo(target)) error("Could not store ${incoming.name}")
        return inspectFile(context, target)
    }

    fun importFromUri(context: Context, uri: Uri): SavedApk {
        val incoming = createIncomingFile(context, resolveDisplayName(context, uri))
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                incoming.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: error("Could not read incoming file stream")
            return commitIncoming(context, incoming)
        } finally {
            incoming.delete()
        }
    }

    fun getOwnApkFile(context: Context): File? {
        val path = context.applicationInfo?.sourceDir ?: return null
        val file = File(path)
        return if (file.isFile && file.canRead()) file else null
    }

    fun downloadFromUrl(
        context: Context,
        rawUrl: String,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): SavedApk {
        val trimmed = rawUrl.trim()
        val normalized = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }

        val url = URL(normalized)
        val protocol = url.protocol.lowercase()
        if (protocol != "http" && protocol != "https") {
            error("Only http:// or https:// URLs are supported")
        }

        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "GET"
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("Server returned HTTP $code")
            }

            val contentDisposition = conn.getHeaderField("Content-Disposition")
            val headerName = parseFilenameFromDisposition(contentDisposition)
            val pathName = conn.url.path
                ?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            val fileName = headerName ?: pathName ?: "downloaded_file"

            val incoming = createIncomingFile(context, fileName)
            try {
                saveBody(conn, incoming, onProgress)
                return commitIncoming(context, incoming)
            } finally {
                incoming.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Streams the response to [target] and fails unless all of it arrived. */
    fun saveBody(
        conn: HttpURLConnection,
        target: File,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val totalBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            conn.contentLengthLong
        } else {
            conn.contentLength.toLong()
        }
        var received = 0L
        var lastReported = 0L
        conn.inputStream.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    received += read
                    if (received - lastReported >= 256 * 1024 || received == totalBytes) {
                        lastReported = received
                        onProgress(received, totalBytes)
                    }
                }
            }
        }
        if (received == 0L) throw IOException("Downloaded file was empty")
        if (totalBytes > 0 && received != totalBytes) throw IOException("Download was cut off")
    }

    private fun parseFilenameFromDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename="?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    fun listSaved(context: Context): List<SavedApk> {
        val files = storageDir(context)
            .listFiles { f -> f.isFile }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        return files.map { inspectFile(context, it) }
    }

    fun delete(context: Context, apk: SavedApk): Boolean {
        inspected.remove(apk.file.name)
        hashPrefs(context).edit().remove(apk.file.name).apply()
        return apk.file.delete()
    }

    fun saveCopyToDownloads(context: Context, item: SavedApk): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, item.displayName)
                put(MediaStore.Downloads.MIME_TYPE, item.mimeType)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/QuickAPK"
                )
            }
            val resolver = context.contentResolver
            val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(destUri)?.use { out ->
                item.file.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            return destUri
        } else {
            val dir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "QuickAPK"
            ).apply { mkdirs() }
            val outFile = File(dir, item.displayName)
            item.file.inputStream().use { input ->
                outFile.outputStream().use { out ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            return fileProviderUri(context, outFile)
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val contentUri = fileProviderUri(context, apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildOpenIntent(context: Context, item: SavedApk): Intent {
        if (item.isApk) {
            return buildInstallIntent(context, item.file)
        }
        val contentUri = fileProviderUri(context, item.file)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return Intent.createChooser(viewIntent, "Open ${item.displayName}")
    }

    fun buildShareIntent(context: Context, item: SavedApk): Intent {
        val contentUri = fileProviderUri(context, item.file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_TITLE, item.displayName)
            clipData = ClipData.newRawUri(item.displayName, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Quick Share ${item.displayName}")
    }

    private fun fileProviderUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.apkprovider", file)

    private val inspected = ConcurrentHashMap<String, SavedApk>()

    private fun hashPrefs(context: Context) =
        context.getSharedPreferences("sha256_cache", Context.MODE_PRIVATE)

    /** Stored files never change, so each one is parsed once per process and hashed only once. */
    private fun inspectFile(context: Context, file: File): SavedApk {
        inspected[file.name]
            ?.takeIf { it.file == file && it.sizeBytes == file.length() && it.receivedAt == file.lastModified() }
            ?.let { return it }
        return readFileDetails(context, file).also { inspected[file.name] = it }
    }

    private fun cachedSha256(context: Context, file: File): String {
        val prefs = hashPrefs(context)
        val stamp = "${file.length()}:${file.lastModified()}:"
        prefs.getString(file.name, null)
            ?.takeIf { it.startsWith(stamp) }
            ?.let { return it.removePrefix(stamp) }
        return computeSha256(file).also { prefs.edit().putString(file.name, stamp + it).apply() }
    }

    private fun readFileDetails(context: Context, file: File): SavedApk {
        val cleanName = file.name.replaceFirst(Regex("^\\d+_"), "")
        val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
        val isApk = ext == "apk"
        val mimeType = when {
            isApk -> "application/vnd.android.package-archive"
            ext.isNotBlank() -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
            else -> "application/octet-stream"
        }
        val badge = if (ext.isNotBlank()) ext.take(4).uppercase(Locale.US) else "FILE"

        val pkgInfo = if (isApk) {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    file.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(file.absolutePath, 0)
            }
        } else {
            null
        }

        return SavedApk(
            file = file,
            displayName = cleanName,
            isApk = isApk,
            mimeType = mimeType,
            extensionBadge = badge,
            sizeBytes = file.length(),
            receivedAt = file.lastModified(),
            packageName = pkgInfo?.packageName,
            versionName = pkgInfo?.versionName,
            versionCode = pkgInfo?.let { PackageInfoCompat.getLongVersionCode(it) },
            sha256 = cachedSha256(context, file),
        )
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "received_file"
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
