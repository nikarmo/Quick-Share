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
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest

data class SavedApk(
    val file: File,
    val displayName: String,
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

    fun createDestinationFile(context: Context, rawName: String): File {
        val displayName = if (rawName.endsWith(".apk", ignoreCase = true)) rawName else "$rawName.apk"
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(storageDir(context), "${System.currentTimeMillis()}_$safeName")
    }

    fun inspectSavedFile(context: Context, file: File): SavedApk = inspectFile(context, file)

    fun importFromUri(context: Context, uri: Uri): SavedApk {
        val rawName = resolveDisplayName(context, uri)
        val destFile = createDestinationFile(context, rawName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Could not read incoming APK stream")

        return inspectFile(context, destFile)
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
            val fileName = headerName ?: pathName ?: "downloaded.apk"

            val totalBytes = conn.contentLengthLong
            val destFile = createDestinationFile(context, fileName)
            try {
                conn.inputStream.use { input ->
                    destFile.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var received = 0L
                        var lastReported = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            received += read
                            if (received - lastReported >= 256 * 1024 || (totalBytes > 0 && received >= totalBytes)) {
                                lastReported = received
                                onProgress(received, totalBytes)
                            }
                        }
                    }
                }
                if (destFile.length() <= 0L) {
                    destFile.delete()
                    error("Downloaded file was empty")
                }
                return inspectFile(context, destFile)
            } catch (e: Exception) {
                destFile.delete()
                throw e
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseFilenameFromDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename="?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    fun listSaved(context: Context): List<SavedApk> {
        val files = storageDir(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        return files.map { inspectFile(context, it) }
    }

    fun delete(apk: SavedApk): Boolean = apk.file.delete()

    fun saveCopyToDownloads(context: Context, apk: SavedApk): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, apk.displayName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/QuickAPK"
            )
        }
        val resolver = context.contentResolver
        val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(destUri)?.use { out ->
            apk.file.inputStream().use { input ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
        }
        return destUri
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val contentUri = fileProviderUri(context, apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildShareIntent(context: Context, apk: SavedApk): Intent {
        val contentUri = fileProviderUri(context, apk.file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_TITLE, apk.displayName)
            clipData = ClipData.newRawUri(apk.displayName, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Quick Share ${apk.displayName}")
    }

    private fun fileProviderUri(context: Context, apkFile: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.apkprovider", apkFile)

    private fun inspectFile(context: Context, file: File): SavedApk {
        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, 0)
        }

        val cleanName = file.name.replaceFirst(Regex("^\\d+_"), "")
        return SavedApk(
            file = file,
            displayName = cleanName,
            sizeBytes = file.length(),
            receivedAt = file.lastModified(),
            packageName = pkgInfo?.packageName,
            versionName = pkgInfo?.versionName,
            versionCode = pkgInfo?.longVersionCode,
            sha256 = computeSha256(file),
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
        return uri.lastPathSegment?.substringAfterLast('/') ?: "received.apk"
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
