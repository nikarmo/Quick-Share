package dev.quickapk.receiver

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var server: LocalApkServer
    private lateinit var quickShareEmulator: QuickShareEmulator

    private lateinit var quickShareStatusView: TextView
    private lateinit var urlView: TextView
    private lateinit var qrImageView: ImageView
    private lateinit var downloadUrlInput: EditText
    private lateinit var statusView: TextView
    private lateinit var autoInstallCheck: CheckBox
    private lateinit var listContainer: LinearLayout
    private var pendingInstallAfterPermission: SavedApk? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRootView())

        // 1. Start Google Quick Share LAN Receiver Emulator (_FC9F5ED42C8A._tcp.)
        quickShareEmulator = QuickShareEmulator(
            context = this,
            deviceName = "Car Radio",
            onStatus = { msg ->
                runOnUiThread {
                    quickShareStatusView.text = msg
                }
            },
            onFileReceived = { saved ->
                val all = ApkStore.listSaved(this)
                runOnUiThread {
                    statusView.text = "Received ${saved.displayName} via Quick Share!"
                    renderList(all)
                    if (autoInstallCheck.isChecked) {
                        launchInstaller(saved)
                    }
                }
            }
        )
        quickShareEmulator.start()

        // 2. Start Backup Local Wi-Fi / Hotspot QR Code HTTP Receiver
        server = LocalApkServer(
            context = this,
            onApkReceived = { saved ->
                val all = ApkStore.listSaved(this)
                runOnUiThread {
                    statusView.text = "Received ${saved.displayName} over Wi-Fi!"
                    renderList(all)
                    if (autoInstallCheck.isChecked) {
                        launchInstaller(saved)
                    }
                }
            },
            onUploadProgress = { name, received, total ->
                val pct = ((received * 100) / total.coerceAtLeast(1L)).toInt()
                runOnUiThread {
                    statusView.text = "Receiving $name ($pct%)..."
                }
            }
        )
        server.start()

        updateConnectionBanner()
        refreshList()
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::quickShareEmulator.isInitialized) {
            quickShareEmulator.stop()
        }
        if (::server.isInitialized) {
            server.stop()
        }
        worker.shutdownNow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateConnectionBanner()
        val pending = pendingInstallAfterPermission
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPermission = null
            startActivity(ApkStore.buildInstallIntent(this, pending.file))
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_APK || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.data?.let { uris.add(it) }
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }
        if (uris.isNotEmpty()) {
            importUris(uris.distinct())
        }
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val uris = when (incoming.action) {
            Intent.ACTION_VIEW -> listOfNotNull(incoming.data)
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
            )
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                incoming,
                Intent.EXTRA_STREAM,
                Uri::class.java
            )?.filterNotNull().orEmpty()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        importUris(uris)
    }

    private fun importUris(uris: List<Uri>) {
        statusView.text = "Importing ${uris.size} APK file(s)..."
        worker.execute {
            val saved = uris.mapNotNull { uri ->
                runCatching { ApkStore.importFromUri(this, uri) }.getOrNull()
            }
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                if (saved.isEmpty()) {
                    statusView.text = "Could not read incoming APK."
                } else {
                    statusView.text = "Received ${saved.first().displayName}"
                    if (autoInstallCheck.isChecked) {
                        launchInstaller(saved.first())
                    }
                }
                renderList(all)
            }
        }
    }

    private fun updateConnectionBanner() {
        val ip = LocalApkServer.getLocalIpv4Address()
        if (ip == null) {
            urlView.text = "Connect radio to your phone's hotspot (no internet needed)"
            qrImageView.visibility = View.GONE
            return
        }
        val url = "http://$ip:${server.port}"
        urlView.text = url
        qrImageView.visibility = View.VISIBLE
        qrImageView.setImageBitmap(generateQrBitmap(url, dp(170)))
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun refreshList() {
        worker.execute {
            val all = ApkStore.listSaved(this)
            runOnUiThread { renderList(all) }
        }
    }

    @Suppress("DEPRECATION")
    private fun openApkPicker() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/vnd.android.package-archive", "application/octet-stream")
            )
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(picker, REQ_PICK_APK)
    }

    private fun launchInstaller(apk: SavedApk) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPermission = apk
            Toast.makeText(
                this,
                "Allow 'Install unknown apps' for QuickAPK, then return.",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        startActivity(ApkStore.buildInstallIntent(this, apk.file))
    }

    private fun shareViaSystem(apk: SavedApk) {
        startActivity(ApkStore.buildShareIntent(this, apk))
    }

    private fun saveToDownloads(apk: SavedApk) {
        worker.execute {
            val ok = runCatching { ApkStore.saveCopyToDownloads(this, apk) != null }.getOrDefault(false)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Saved to Downloads/QuickAPK" else "Failed to save copy",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadApkFromUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            Toast.makeText(this, "Enter an APK URL first.", Toast.LENGTH_SHORT).show()
            return
        }
        statusView.text = "Downloading from $trimmed..."
        worker.execute {
            val result = runCatching {
                ApkStore.downloadFromUrl(this, trimmed) { received, total ->
                    runOnUiThread {
                        statusView.text = if (total > 0) {
                            val pct = ((received * 100) / total).toInt().coerceIn(0, 100)
                            "Downloading from URL ($pct%)..."
                        } else {
                            val mb = String.format(Locale.US, "%.2f MB", received / (1024.0 * 1024.0))
                            "Downloading from URL ($mb)..."
                        }
                    }
                }
            }
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                result.onSuccess { saved ->
                    downloadUrlInput.text?.clear()
                    statusView.text = "Downloaded ${saved.displayName}"
                    renderList(all)
                    if (autoInstallCheck.isChecked) {
                        launchInstaller(saved)
                    }
                }.onFailure { err ->
                    statusView.text = "Download failed: ${err.message ?: "check URL and Wi-Fi"}"
                }
            }
        }
    }

    private fun deleteApk(apk: SavedApk) {
        worker.execute {
            ApkStore.delete(apk)
            val remaining = ApkStore.listSaved(this)
            runOnUiThread {
                statusView.text = "Removed ${apk.displayName}"
                renderList(remaining)
            }
        }
    }

    private fun buildRootView(): ScrollView {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F8FA"))
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }

        val title = TextView(this).apply {
            text = "QuickAPK"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }

        val subtitle = TextView(this).apply {
            text = "Emulates a Quick Share target on this radio + offline Wi-Fi QR upload."
            textSize = 14f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, dp(14))
        }

        // Card 1: Quick Share Target Emulator
        val qsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val qsHeading = TextView(this).apply {
            text = "Quick Share Receiver (Emulated)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }

        quickShareStatusView = TextView(this).apply {
            text = "Starting Quick Share broadcast..."
            textSize = 13f
            setTextColor(Color.parseColor("#15803D"))
            setPadding(0, dp(4), 0, dp(6))
        }

        val qsHint = TextView(this).apply {
            text = "Connect this radio to your phone's hotspot (no internet needed), then tap Share → Quick Share on your phone and pick \"Car Radio\"."
            textSize = 12f
            setTextColor(Color.parseColor("#475569"))
        }

        qsCard.addView(qsHeading)
        qsCard.addView(quickShareStatusView)
        qsCard.addView(qsHint)

        // Card 2: Direct Offline QR Upload Fallback
        val receiveCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val qrHeading = TextView(this).apply {
            text = "Fallback Wi-Fi URL (Send or Download)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }

        val qrHint = TextView(this).apply {
            text = "Open this URL on the other phone or radio to upload .apk files or download any APK (including QuickAPK itself) directly from the browser."
            textSize = 12f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, dp(4))
        }

        urlView = TextView(this).apply {
            text = "Starting local receiver..."
            textSize = 16f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#15803D"))
            setPadding(0, dp(4), 0, dp(10))
        }

        qrImageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(170), dp(170)).apply {
                gravity = Gravity.START
                bottomMargin = dp(10)
            }
        }

        downloadUrlInput = EditText(this).apply {
            hint = "Paste URL to download .apk (e.g. http://192.168.43.1:8080/quickapk.apk)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 13f
            setSingleLine(true)
            setTextColor(Color.parseColor("#0F172A"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#F8FAFC"))
                setStroke(dp(1), Color.parseColor("#CBD5E1"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        urlRow.addView(downloadUrlInput)
        urlRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        urlRow.addView(createButton("Download", primary = true) {
            downloadApkFromUrl(downloadUrlInput.text?.toString().orEmpty())
        })

        autoInstallCheck = CheckBox(this).apply {
            text = "Open Android installer automatically when an .apk arrives"
            isChecked = true
            textSize = 13f
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(dp(4), 0, 0, dp(10))
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, 0)
        }
        actionRow.addView(createButton("Refresh Network", primary = true) {
            updateConnectionBanner()
            if (::quickShareEmulator.isInitialized) {
                quickShareEmulator.reannounce()
            }
            refreshList()
        })
        actionRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(10), 1) })
        actionRow.addView(createButton("Pick .apk", primary = false) { openApkPicker() })

        receiveCard.addView(qrHeading)
        receiveCard.addView(qrHint)
        receiveCard.addView(urlView)
        receiveCard.addView(qrImageView)
        receiveCard.addView(urlRow)
        receiveCard.addView(autoInstallCheck)
        receiveCard.addView(actionRow)

        statusView = TextView(this).apply {
            text = "Waiting for incoming .apk files..."
            textSize = 13f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(10))
        }

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        container.addView(title)
        container.addView(subtitle)
        container.addView(qsCard)
        container.addView(receiveCard)
        container.addView(statusView)
        container.addView(listContainer)

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F8FA"))
            isFillViewport = true
            addView(container)
        }

        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return root
    }

    private fun renderList(apks: List<SavedApk>) {
        listContainer.removeAllViews()
        if (apks.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No received APKs yet. Files sent via Quick Share or Wi-Fi will appear here."
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                background = cardBackground()
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            listContainer.addView(empty)
            return
        }

        apks.forEach { apk ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBackground()
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }

            val nameView = TextView(this).apply {
                text = apk.displayName
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            }

            val sizeMb = String.format(Locale.US, "%.2f MB", apk.sizeBytes / (1024.0 * 1024.0))
            val metaText = buildString {
                append(apk.packageName ?: "Unknown package")
                if (!apk.versionName.isNullOrBlank()) {
                    append(" · v${apk.versionName}")
                }
                append(" · $sizeMb")
            }
            val metaView = TextView(this).apply {
                text = metaText
                textSize = 12f
                setTextColor(Color.parseColor("#475569"))
                setPadding(0, dp(4), 0, dp(4))
            }

            val hashView = TextView(this).apply {
                text = "SHA-256: ${apk.sha256.take(24)}..."
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, 0, 0, dp(12))
            }

            val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row1.addView(createButton("Install", primary = true) { launchInstaller(apk) })
            row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            row1.addView(createButton("Share", primary = false) { shareViaSystem(apk) })
            row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            row1.addView(createButton("Save Copy", primary = false) { saveToDownloads(apk) })
            row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            row1.addView(createButton("Delete", primary = false, destructive = true) { deleteApk(apk) })

            card.addView(nameView)
            card.addView(metaView)
            card.addView(hashView)
            card.addView(row1)
            listContainer.addView(card)
        }
    }

    private fun createButton(
        label: String,
        primary: Boolean,
        destructive: Boolean = false,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minimumHeight = dp(46)
        minHeight = dp(46)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        val bg = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            when {
                primary -> setColor(Color.parseColor("#15803D"))
                destructive -> {
                    setColor(Color.WHITE)
                    setStroke(dp(1), Color.parseColor("#FECACA"))
                }
                else -> {
                    setColor(Color.WHITE)
                    setStroke(dp(1), Color.parseColor("#CBD5E1"))
                }
            }
        }
        background = bg
        setTextColor(
            when {
                primary -> Color.WHITE
                destructive -> Color.parseColor("#B91C1C")
                else -> Color.parseColor("#0F172A")
            }
        )
        setOnClickListener { onClick() }
    }

    private fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(Color.WHITE)
        setStroke(dp(1), Color.parseColor("#E2E8F0"))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PICK_APK = 1001
    }
}
