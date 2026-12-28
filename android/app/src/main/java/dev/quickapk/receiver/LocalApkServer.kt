package dev.quickapk.receiver

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalApkServer(
    private val context: Context,
    /** Null lets anyone on the same network in. */
    @Volatile var pin: AccessPin?,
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

            // The page itself and the QuickAPK installer are public; stored files are not.
            val isPrivate = pathOnly == "/api/files" || pathOnly == "/upload" ||
                pathOnly.startsWith("/download/")
            if (isPrivate) {
                // Without a PIN, a website open in someone's browser could otherwise send files here.
                val origin = headers["origin"]
                if (origin != null && !origin.equals("http://${headers["host"]}", ignoreCase = true)) {
                    writeResponse(
                        output, 403, "Forbidden", "application/json",
                        """{"ok":false,"error":"Other websites are not allowed"}""".toByteArray()
                    )
                    return
                }
                val address = client.inetAddress?.hostAddress.orEmpty()
                when (pin?.check(parseQueryParam(query, "pin"), address)) {
                    null, AccessPin.Result.OK -> Unit
                    AccessPin.Result.WRONG -> {
                        writeResponse(
                            output, 401, "Unauthorized", "application/json",
                            """{"ok":false,"error":"Wrong PIN"}""".toByteArray()
                        )
                        return
                    }
                    AccessPin.Result.LOCKED -> {
                        writeResponse(
                            output, 429, "Too Many Requests", "application/json",
                            """{"ok":false,"error":"Too many wrong PINs"}""".toByteArray()
                        )
                        return
                    }
                }
            }

            when {
                method == "GET" && (pathOnly == "/" || pathOnly == "/index.html") -> {
                    writeResponse(
                        output,
                        200,
                        "OK",
                        "text/html; charset=utf-8",
                        FALLBACK_PAGE_HTML.toByteArray(StandardCharsets.UTF_8)
                    )
                }
                method == "GET" && pathOnly == "/fallback.html" -> {
                    writeResponse(
                        output,
                        200,
                        "OK",
                        "text/html; charset=utf-8",
                        FALLBACK_PAGE_HTML.toByteArray(StandardCharsets.UTF_8),
                        downloadName = "quickapk-fallback.html"
                    )
                }
                method == "GET" && pathOnly == "/api/files" -> {
                    val json = buildFilesJson()
                    writeResponse(
                        output,
                        200,
                        "OK",
                        "application/json; charset=utf-8",
                        json.toByteArray(StandardCharsets.UTF_8)
                    )
                }
                (method == "GET" || method == "HEAD") && pathOnly == "/quickapk.apk" -> {
                    val ownApk = ApkStore.getOwnApkFile(context)
                    if (ownApk != null) {
                        streamFileResponse(
                            output,
                            ownApk,
                            "QuickAPK.apk",
                            "application/vnd.android.package-archive",
                            headOnly = method == "HEAD"
                        )
                    } else {
                        writeResponse(
                            output,
                            404,
                            "Not Found",
                            "text/plain; charset=utf-8",
                            "QuickAPK installer unavailable".toByteArray(StandardCharsets.UTF_8)
                        )
                    }
                }
                (method == "GET" || method == "HEAD") && pathOnly.startsWith("/download/") -> {
                    val encodedName = pathOnly.removePrefix("/download/")
                    val requestedName = runCatching {
                        URLDecoder.decode(encodedName, "UTF-8")
                    }.getOrNull()
                    val match = if (requestedName != null) {
                        ApkStore.listSaved(context).firstOrNull { it.file.name == requestedName }
                    } else {
                        null
                    }
                    if (match != null && match.file.isFile) {
                        streamFileResponse(
                            output,
                            match.file,
                            match.displayName,
                            match.mimeType,
                            headOnly = method == "HEAD"
                        )
                    } else {
                        writeResponse(
                            output,
                            404,
                            "Not Found",
                            "text/plain; charset=utf-8",
                            "File not found".toByteArray(StandardCharsets.UTF_8)
                        )
                    }
                }
                method == "OPTIONS" -> {
                    writeResponse(output, 204, "No Content", "text/plain", ByteArray(0))
                }
                method == "POST" && pathOnly == "/upload" -> {
                    handleUpload(input, output, headers, query)
                }
                else -> {
                    writeResponse(
                        output,
                        404,
                        "Not Found",
                        "text/plain; charset=utf-8",
                        "Not found".toByteArray(StandardCharsets.UTF_8)
                    )
                }
            }
        }
    }

    private fun buildFilesJson(): String {
        val files = ApkStore.listSaved(context)
        val items = files.joinToString(",") { item ->
            val encodedFile = URLEncoder.encode(item.file.name, "UTF-8").replace("+", "%20")
            """{"name":"${escapeJson(item.displayName)}","packageName":"${escapeJson(item.packageName ?: "")}","isApk":${item.isApk},"badge":"${escapeJson(item.extensionBadge)}","mimeType":"${escapeJson(item.mimeType)}","size":${item.sizeBytes},"url":"/download/$encodedFile"}"""
        }
        val hasOwnApk = ApkStore.getOwnApkFile(context) != null
        return """{"hasOwnApk":$hasOwnApk,"files":[$items]}"""
    }

    private fun escapeJson(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun streamFileResponse(
        output: OutputStream,
        file: File,
        downloadName: String,
        contentType: String,
        headOnly: Boolean = false,
    ) {
        val safeDownloadName = downloadName.replace(Regex("""["\r\n\\/]"""), "_")
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"$safeDownloadName\"\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly) {
            val buffer = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
        output.flush()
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
            ?: "transferred_file"

        val incoming = ApkStore.createIncomingFile(context, fileName)
        try {
            val buffer = ByteArray(64 * 1024)
            var received = 0L
            var lastReported = 0L

            incoming.outputStream().use { out ->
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
                writeResponse(
                    output,
                    400,
                    "Bad Request",
                    "application/json",
                    """{"ok":false,"error":"Incomplete upload"}""".toByteArray()
                )
                return
            }

            val saved = ApkStore.commitIncoming(context, incoming)
            onApkReceived(saved)

            val escapedName = escapeJson(saved.displayName)
            val json = """{"ok":true,"name":"$escapedName","size":${saved.sizeBytes}}"""
            writeResponse(output, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            val msg = escapeJson(e.message ?: "Upload failed")
            writeResponse(
                output,
                500,
                "Internal Server Error",
                "application/json",
                """{"ok":false,"error":"$msg"}""".toByteArray(StandardCharsets.UTF_8)
            )
        } finally {
            incoming.delete()
        }
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        downloadName: String? = null,
    ) {
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            if (!downloadName.isNullOrBlank()) {
                val safe = downloadName.replace(Regex("""["\r\n\\/]"""), "_")
                append("Content-Disposition: attachment; filename=\"$safe\"\r\n")
            }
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

        private val FALLBACK_PAGE_HTML = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Quick Share — QuickAPK</title>
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  body {
    margin: 0;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", system-ui, sans-serif;
    background: #080a0f;
    color: #f5f7fb;
    padding: 20px 16px 36px;
  }
  .wrap { max-width: 560px; margin: 0 auto; display: flex; flex-direction: column; gap: 16px; }
  .header { display: flex; align-items: center; justify-content: space-between; padding: 4px 6px 2px; }
  .brand { font-size: 26px; font-weight: 700; letter-spacing: -0.02em; margin: 0; }
  .subhead { font-size: 13px; color: #9ba5b8; margin-top: 2px; }
  .card {
    background: #151923;
    border: 1px solid #232938;
    border-radius: 28px;
    padding: 22px;
  }
  .card-head { display: flex; align-items: center; gap: 14px; margin-bottom: 14px; }
  .icon-circle {
    width: 48px; height: 48px; border-radius: 24px;
    background: #162947; color: #6ea8ff;
    display: flex; align-items: center; justify-content: center; flex-shrink: 0;
  }
  h2 { margin: 0; font-size: 18px; font-weight: 700; }
  p { margin: 4px 0 0; color: #9ba5b8; font-size: 13px; line-height: 1.45; }
  .tabs {
    display: flex; gap: 6px; padding: 5px;
    background: #0d1017; border: 1px solid #232938; border-radius: 22px;
    margin-top: 16px;
  }
  .tab {
    flex: 1; min-height: 44px; border: 0; border-radius: 18px;
    background: transparent; color: #9ba5b8;
    font-size: 14px; font-weight: 600; cursor: pointer;
  }
  .tab.active { background: #2b7fff; color: #ffffff; }
  .btn {
    display: inline-flex; align-items: center; justify-content: center;
    width: 100%; min-height: 52px; border: 0; border-radius: 20px;
    background: #2b7fff; color: #ffffff;
    font-size: 15px; font-weight: 600; cursor: pointer;
    text-decoration: none; padding: 12px 18px;
    transition: transform 0.12s ease, background 0.15s ease;
  }
  .btn:active { transform: scale(0.985); }
  .btn-tonal { background: #222838; color: #f5f7fb; margin-top: 10px; }
  .btn:disabled { opacity: 0.5; }
  input[type=file] { display: none; }
  [hidden] { display: none !important; }
  .pin {
    width: 100%; min-height: 56px; margin-bottom: 12px; border-radius: 18px;
    border: 1px solid #232938; background: #0d1017; color: #f5f7fb;
    font-size: 24px; font-weight: 700; letter-spacing: 0.3em; text-align: center;
  }
  .bar-bg { margin-top: 16px; height: 8px; border-radius: 999px; background: #222838; overflow: hidden; display: none; }
  .bar { height: 100%; width: 0%; background: #2b7fff; transition: width 0.1s linear; }
  .log { margin-top: 12px; font-size: 13px; color: #9ba5b8; white-space: pre-wrap; }
  .list { display: flex; flex-direction: column; margin-top: 14px; border-top: 1px solid #222836; }
  .row {
    display: flex; align-items: center; justify-content: space-between; gap: 12px;
    padding: 14px 2px; border-bottom: 1px solid #222836;
  }
  .row:last-child { border-bottom: 0; padding-bottom: 2px; }
  .apk-badge {
    width: 44px; height: 44px; border-radius: 14px;
    background: #162947; color: #6ea8ff;
    display: flex; align-items: center; justify-content: center;
    font-size: 11px; font-weight: 700; flex-shrink: 0;
  }
  .other-badge {
    background: #232038; color: #c4b5fd;
  }
  .meta { min-width: 0; flex: 1; }
  .name { font-size: 15px; font-weight: 600; color: #f5f7fb; word-break: break-word; }
  .sub { font-size: 12px; color: #9ba5b8; margin-top: 3px; }
  .dl {
    flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center;
    min-height: 44px; padding: 10px 18px; border-radius: 18px;
    background: #2b7fff; color: #ffffff;
    font-size: 14px; font-weight: 600; text-decoration: none;
  }
  .empty { font-size: 13px; color: #7e89a0; padding: 16px 2px 2px; }
</style>
</head>
<body>
  <div class="wrap">
    <div class="header">
      <div>
        <h1 class="brand">Quick Share</h1>
        <div class="subhead">QuickAPK · Local Wi-Fi Transfer</div>
      </div>
    </div>

    <form id="pinCard" class="card" hidden>
      <h2>Enter the PIN</h2>
      <p style="margin-bottom:14px">It is shown under the address in QuickAPK on the other device.</p>
      <input id="pinInput" class="pin" aria-label="PIN" inputmode="numeric" autocomplete="off" maxlength="6" />
      <button class="btn" type="submit">Unlock</button>
      <div id="pinLog" class="log" role="alert"></div>
    </form>

    <div class="card">
      <div class="card-head">
        <div class="icon-circle" aria-hidden="true">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>
        </div>
        <div>
          <h2>Download from This Device</h2>
          <p>Switch between Android apps (.apk) and other shared files.</p>
        </div>
      </div>
      <a id="ownApkBtn" class="btn" href="/quickapk.apk" download="QuickAPK.apk">Download QuickAPK.apk</a>
      <a class="btn btn-tonal" href="/fallback.html" download="quickapk-fallback.html">Save Offline Page (.html)</a>

      <div id="filesArea" hidden>
      <div class="tabs">
        <button id="tabApk" class="tab active" type="button">APKs (0)</button>
        <button id="tabOther" class="tab" type="button">Other files (0)</button>
      </div>
      <div id="fileList" class="list"><div class="empty">Checking files...</div></div>
      </div>
    </div>

    <div id="uploadCard" class="card" hidden>
      <div class="card-head">
        <div class="icon-circle" aria-hidden="true">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>
        </div>
        <div>
          <h2>Send Files to This Device</h2>
          <p>Pick .apk apps, music, ZIPs, photos, or any other files over local Wi-Fi.</p>
        </div>
      </div>
      <input id="picker" type="file" multiple />
      <button id="sendBtn" class="btn" type="button">Select Files to Send</button>
      <div id="barBg" class="bar-bg"><div id="bar" class="bar"></div></div>
      <div id="log" class="log">Ready.</div>
    </div>
  </div>
<script>
  const picker = document.getElementById('picker');
  const sendBtn = document.getElementById('sendBtn');
  const barBg = document.getElementById('barBg');
  const bar = document.getElementById('bar');
  const log = document.getElementById('log');
  const fileList = document.getElementById('fileList');
  const ownApkBtn = document.getElementById('ownApkBtn');
  const tabApk = document.getElementById('tabApk');
  const tabOther = document.getElementById('tabOther');

  const pinCard = document.getElementById('pinCard');
  const pinInput = document.getElementById('pinInput');
  const pinLog = document.getElementById('pinLog');
  const filesArea = document.getElementById('filesArea');
  const uploadCard = document.getElementById('uploadCard');

  // The QR code carries the PIN; move it out of the address bar and keep it for this tab.
  let pin = new URLSearchParams(location.search).get('pin') || '';
  try {
    if (pin) sessionStorage.setItem('pin', pin);
    else pin = sessionStorage.getItem('pin') || '';
  } catch {}
  if (location.search) history.replaceState(null, '', location.pathname);

  function withPin(url) {
    return url + (url.includes('?') ? '&' : '?') + 'pin=' + encodeURIComponent(pin);
  }

  function setLocked(locked, message) {
    pinCard.hidden = !locked;
    filesArea.hidden = locked;
    uploadCard.hidden = locked;
    pinLog.textContent = message || '';
    if (locked) pinInput.focus();
  }

  pinCard.onsubmit = (e) => {
    e.preventDefault();
    pin = pinInput.value.trim();
    pinInput.value = '';
    loadFiles();
  };

  let activeTab = 'apk';
  let allFiles = [];

  function formatSize(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
  }

  function renderFiles() {
    const apks = allFiles.filter((f) => f.isApk);
    const others = allFiles.filter((f) => !f.isApk);
    tabApk.textContent = 'APKs (' + apks.length + ')';
    tabOther.textContent = 'Other files (' + others.length + ')';
    tabApk.className = activeTab === 'apk' ? 'tab active' : 'tab';
    tabOther.className = activeTab === 'other' ? 'tab active' : 'tab';

    const shown = activeTab === 'apk' ? apks : others;
    fileList.innerHTML = '';
    if (!shown.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = activeTab === 'apk'
        ? 'No .apk files stored on this device yet.'
        : 'No other files stored on this device yet.';
      fileList.appendChild(empty);
      return;
    }

    shown.forEach((f) => {
      const row = document.createElement('div');
      row.className = 'row';

      const badge = document.createElement('div');
      badge.className = f.isApk ? 'apk-badge' : 'apk-badge other-badge';
      badge.textContent = f.badge || (f.isApk ? 'APK' : 'FILE');

      const meta = document.createElement('div');
      meta.className = 'meta';

      const name = document.createElement('div');
      name.className = 'name';
      name.textContent = f.name;

      const sub = document.createElement('div');
      sub.className = 'sub';
      const detail = f.isApk ? (f.packageName || 'Android package') : (f.mimeType || 'File');
      sub.textContent = detail + ' · ' + formatSize(f.size);

      meta.appendChild(name);
      meta.appendChild(sub);

      const dl = document.createElement('a');
      dl.className = 'dl';
      dl.href = withPin(f.url);
      dl.setAttribute('download', f.name);
      dl.textContent = 'Download';

      row.appendChild(badge);
      row.appendChild(meta);
      row.appendChild(dl);
      fileList.appendChild(row);
    });
  }

  tabApk.onclick = () => { activeTab = 'apk'; renderFiles(); };
  tabOther.onclick = () => { activeTab = 'other'; renderFiles(); };

  async function loadFiles() {
    try {
      const res = await fetch(withPin('/api/files'), { cache: 'no-store' });
      if (res.status === 401 || res.status === 429) {
        const message = res.status === 429 ? 'Too many wrong PINs. Wait a minute.' : (pin ? 'Wrong PIN.' : '');
        pin = '';
        try { sessionStorage.removeItem('pin'); } catch {}
        setLocked(true, message);
        return;
      }
      try { sessionStorage.setItem('pin', pin); } catch {}
      setLocked(false);
      const data = await res.json();
      if (!data.hasOwnApk) ownApkBtn.style.display = 'none';
      allFiles = data.files || [];
      renderFiles();
    } catch {
      filesArea.hidden = false;
      fileList.innerHTML = '<div class="empty">Could not load file list.</div>';
    }
  }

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
        log.textContent = 'Sent ' + file.name + '!';
        await loadFiles();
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
      xhr.open('POST', withPin('/upload?name=' + encodeURIComponent(file.name)), true);
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable) {
          bar.style.width = Math.round((e.loaded / e.total) * 100) + '%';
        }
      };
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) resolve();
        else {
          if (xhr.status === 401) loadFiles();
          reject(new Error('HTTP ' + xhr.status));
        }
      };
      xhr.onerror = () => reject(new Error('Connection interrupted'));
      xhr.send(file);
    });
  }

  loadFiles();
</script>
</body>
</html>
""".trimIndent()
    }
}
