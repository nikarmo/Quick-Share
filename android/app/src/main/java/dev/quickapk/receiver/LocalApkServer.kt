package dev.quickapk.receiver

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalApkServer(
    private val context: Context,
    private val onApkReceived: (SavedApk) -> Unit,
    private val onUploadProgress: (fileName: String, receivedBytes: Long, totalBytes: Long) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    var port: Int = 8080
        private set

    fun start(): Int {
        if (running.getAndSet(true)) return port
        val socket = runCatching { ServerSocket(8080) }.getOrElse { ServerSocket(0) }
        serverSocket = socket
        port = socket.localPort

        pool.execute {
            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return port
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 60_000
            val input = BufferedInputStream(client.getInputStream(), 64 * 1024)
            val output = client.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }

            val pathOnly = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")

            when {
                method == "GET" && (pathOnly == "/" || pathOnly == "/index.html") -> {
                    writeResponse(output, 200, "OK", "text/html; charset=utf-8", UPLOAD_PAGE_HTML.toByteArray(StandardCharsets.UTF_8))
                }
                method == "OPTIONS" -> {
                    writeResponse(output, 204, "No Content", "text/plain", ByteArray(0))
                }
                method == "POST" && pathOnly == "/upload" -> {
                    handleUpload(input, output, headers, query)
                }
                else -> {
                    writeResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
                }
            }
        }
    }

    private fun handleUpload(
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: String,
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength == null || contentLength <= 0L) {
            writeResponse(
                output,
                400,
                "Bad Request",
                "application/json",
                """{"ok":false,"error":"Missing Content-Length"}""".toByteArray()
            )
            return
        }

        val fileName = parseQueryParam(query, "name")
            ?.ifBlank { null }
            ?: "transferred.apk"

        val destFile = ApkStore.createDestinationFile(context, fileName)
        try {
            val buffer = ByteArray(64 * 1024)
            var received = 0L
            var lastReported = 0L

            destFile.outputStream().use { out ->
                while (received < contentLength) {
                    val toRead = minOf(buffer.size.toLong(), contentLength - received).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    received += read
                    if (received - lastReported >= 256 * 1024 || received == contentLength) {
                        lastReported = received
                        onUploadProgress(fileName, received, contentLength)
                    }
                }
            }

            if (received < contentLength) {
                destFile.delete()
                writeResponse(
                    output,
                    400,
                    "Bad Request",
                    "application/json",
                    """{"ok":false,"error":"Incomplete upload"}""".toByteArray()
                )
                return
            }

            val saved = ApkStore.inspectSavedFile(context, destFile)
            onApkReceived(saved)

            val escapedName = saved.displayName.replace("\\", "\\\\").replace("\"", "\\\"")
            val json = """{"ok":true,"name":"$escapedName","size":${saved.sizeBytes}}"""
            writeResponse(output, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            destFile.delete()
            val msg = (e.message ?: "Upload failed").replace("\"", "'")
            writeResponse(
                output,
                500,
                "Internal Server Error",
                "application/json",
                """{"ok":false,"error":"$msg"}""".toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val raw = out.toString("ISO-8859-1")
                return if (raw.endsWith("\r")) raw.dropLast(1) else raw
            }
            out.write(b)
            if (out.size() > 16 * 1024) return null
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k == key) {
                return runCatching {
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }.getOrNull()
            }
        }
        return null
    }

    companion object {
        fun getLocalIpv4Address(): String? {
            val candidates = mutableListOf<String>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
                ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (addr.isSiteLocalAddress) {
                            candidates.add(0, ip)
                        } else {
                            candidates.add(ip)
                        }
                    }
                }
            }
            return candidates.firstOrNull()
        }

        private val UPLOAD_PAGE_HTML = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Send APK to Radio — QuickAPK</title>
<style>
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background: #f7f8fa; color: #0f172a; padding: 20px; }
  .wrap { max-width: 480px; margin: 0 auto; background: #fff; border: 1px solid #e2e8f0; border-radius: 16px; padding: 22px; }
  h1 { margin: 0 0 6px; font-size: 20px; }
  p { margin: 0 0 18px; color: #475569; font-size: 14px; line-height: 1.45; }
  .btn { display: block; width: 100%; min-height: 52px; border: 0; border-radius: 12px; background: #15803d; color: #fff; font-size: 16px; font-weight: 600; cursor: pointer; }
  .btn:disabled { opacity: 0.55; }
  input[type=file] { display: none; }
  .bar-bg { margin-top: 16px; height: 10px; border-radius: 999px; background: #e2e8f0; overflow: hidden; display: none; }
  .bar { height: 100%; width: 0%; background: #15803d; transition: width 0.1s linear; }
  .log { margin-top: 14px; font-size: 13px; color: #334155; white-space: pre-wrap; }
</style>
</head>
<body>
  <div class="wrap">
    <h1>Send APK to Radio</h1>
    <p>Pick one or more <strong>.apk</strong> files from your phone to send directly over local Wi-Fi (no internet needed).</p>
    <input id="picker" type="file" accept=".apk,application/vnd.android.package-archive" multiple />
    <button id="sendBtn" class="btn" type="button">Select .apk to Send</button>
    <div id="barBg" class="bar-bg"><div id="bar" class="bar"></div></div>
    <div id="log" class="log">Ready.</div>
  </div>
<script>
  const picker = document.getElementById('picker');
  const sendBtn = document.getElementById('sendBtn');
  const barBg = document.getElementById('barBg');
  const bar = document.getElementById('bar');
  const log = document.getElementById('log');

  sendBtn.onclick = () => picker.click();

  picker.onchange = async () => {
    const files = Array.from(picker.files || []);
    if (!files.length) return;
    sendBtn.disabled = true;
    barBg.style.display = 'block';

    for (let i = 0; i < files.length; i++) {
      const file = files[i];
      log.textContent = 'Sending (' + (i + 1) + '/' + files.length + '): ' + file.name + '...';
      bar.style.width = '0%';
      try {
        await uploadOne(file);
        log.textContent = 'Sent ' + file.name + ' to radio! Check your radio screen to install.';
      } catch (err) {
        log.textContent = 'Failed: ' + (err && err.message ? err.message : err);
        break;
      }
    }
    sendBtn.disabled = false;
    picker.value = '';
  };

  function uploadOne(file) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/upload?name=' + encodeURIComponent(file.name), true);
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable) {
          bar.style.width = Math.round((e.loaded / e.total) * 100) + '%';
        }
      };
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) resolve();
        else reject(new Error('HTTP ' + xhr.status));
      };
      xhr.onerror = () => reject(new Error('Connection interrupted'));
      xhr.send(file);
    });
  }
</script>
</body>
</html>
""".trimIndent()
    }
}
