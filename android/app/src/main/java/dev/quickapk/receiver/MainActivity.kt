package dev.quickapk.receiver

import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.widget.TextViewCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private enum class ActiveTab { RECEIVE, SEND, APKS, OTHER }

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var server: LocalApkServer
    private lateinit var quickShareEmulator: QuickShareEmulator

    private var activeTab: ActiveTab = ActiveTab.RECEIVE
    private var cachedFiles: List<SavedApk> = emptyList()
    private var currentLocalUrl: String? = null
    private var pendingInstallAfterPermission: SavedApk? = null

    private lateinit var tabReceiveBtn: Button
    private lateinit var tabSendBtn: Button
    private lateinit var tabApksBtn: Button
    private lateinit var tabOtherBtn: Button

    private lateinit var receiveSection: LinearLayout
    private lateinit var sendSection: LinearLayout
    private lateinit var apksSection: LinearLayout
    private lateinit var otherSection: LinearLayout

    private lateinit var radarView: QuickShareRadarView
    private lateinit var quickShareStatusView: TextView
    private lateinit var receiveUrlView: TextView
    private lateinit var receiveQrImageView: ImageView
    private lateinit var sendUrlView: TextView
    private lateinit var sendQrImageView: ImageView
    private lateinit var downloadUrlInput: EditText
    private lateinit var statusView: TextView
    private lateinit var autoInstallSwitch: Switch
    private lateinit var latestFileSlot: LinearLayout
    private lateinit var apksContainer: LinearLayout
    private lateinit var otherContainer: LinearLayout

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
                    statusView.text = "Received ${saved.displayName} via Quick Share"
                    cachedFiles = all
                    renderFileViews()
                    if (saved.isApk && autoInstallSwitch.isChecked) {
                        launchInstaller(saved)
                    }
                }
            }
        )
        quickShareEmulator.start()

        // 2. Start Backup Local Wi-Fi / Hotspot QR Code HTTP Receiver & Download Portal
        server = LocalApkServer(
            context = this,
            onApkReceived = { saved ->
                val all = ApkStore.listSaved(this)
                runOnUiThread {
                    statusView.text = "Received ${saved.displayName} over Wi-Fi"
                    cachedFiles = all
                    renderFileViews()
                    if (saved.isApk && autoInstallSwitch.isChecked) {
                        launchInstaller(saved)
                    }
                }
            },
            onUploadProgress = { name, received, total ->
                val pct = ((received * 100) / total.coerceAtLeast(1L)).toInt()
                runOnUiThread {
                    statusView.text = "Receiving $name · $pct%"
                }
            }
        )
        server.start()

        updateTabVisuals()
        updateConnectionBanner()
        refreshList()
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::radarView.isInitialized) {
            radarView.stopPulse()
        }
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
        val canInstall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
        if (pending != null && canInstall) {
            pendingInstallAfterPermission = null
            startActivity(ApkStore.buildInstallIntent(this, pending.file))
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILE || resultCode != RESULT_OK || data == null) return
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
        statusView.text = "Importing ${uris.size} file(s)..."
        worker.execute {
            val saved = uris.mapNotNull { uri ->
                runCatching { ApkStore.importFromUri(this, uri) }.getOrNull()
            }
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                cachedFiles = all
                if (saved.isEmpty()) {
                    statusView.text = "Could not read incoming file."
                } else {
                    val first = saved.first()
                    statusView.text = "Added ${first.displayName}"
                    if (first.isApk && autoInstallSwitch.isChecked && activeTab == ActiveTab.RECEIVE) {
                        launchInstaller(first)
                    }
                }
                renderFileViews()
            }
        }
    }

    private fun updateConnectionBanner() {
        val ip = LocalApkServer.getLocalIpv4Address()
        if (ip == null) {
            currentLocalUrl = null
            val msg = "Connect to phone hotspot (offline works)"
            receiveUrlView.text = msg
            sendUrlView.text = msg
            receiveQrImageView.visibility = View.GONE
            sendQrImageView.visibility = View.GONE
            return
        }
        val url = "http://$ip:${server.port}"
        currentLocalUrl = url
        receiveUrlView.text = url
        sendUrlView.text = url
        val qrBmp = generateQrBitmap(url, dp(152))
        receiveQrImageView.visibility = View.VISIBLE
        receiveQrImageView.setImageBitmap(qrBmp)
        sendQrImageView.visibility = View.VISIBLE
        sendQrImageView.setImageBitmap(qrBmp)
    }

    private fun copyCurrentUrl() {
        val url = currentLocalUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "Connect to Wi-Fi or hotspot first.", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("QuickAPK URL", url))
        Toast.makeText(this, "Copied $url", Toast.LENGTH_SHORT).show()
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.parseColor("#0B0E14") else Color.WHITE)
            }
        }
        return bmp
    }

    private fun refreshList() {
        worker.execute {
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                cachedFiles = all
                renderFileViews()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun openFilePicker(apksOnly: Boolean = false) {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (apksOnly) {
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/vnd.android.package-archive", "application/octet-stream")
                )
            }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(picker, REQ_PICK_FILE)
    }

    private fun openOrInstallItem(item: SavedApk) {
        if (item.isApk) {
            launchInstaller(item)
        } else {
            runCatching {
                startActivity(ApkStore.buildOpenIntent(this, item))
            }.onFailure {
                Toast.makeText(
                    this,
                    "No app installed to open ${item.displayName}. Tap Save to export to Downloads.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun launchInstaller(apk: SavedApk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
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

    private fun shareViaSystem(item: SavedApk) {
        startActivity(ApkStore.buildShareIntent(this, item))
    }

    private fun saveToDownloads(item: SavedApk) {
        worker.execute {
            val ok = runCatching { ApkStore.saveCopyToDownloads(this, item) != null }.getOrDefault(false)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Saved to Downloads/QuickAPK" else "Failed to save copy",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadFileFromUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            Toast.makeText(this, "Enter a file URL first.", Toast.LENGTH_SHORT).show()
            return
        }
        statusView.text = "Downloading from $trimmed..."
        worker.execute {
            val result = runCatching {
                ApkStore.downloadFromUrl(this, trimmed) { received, total ->
                    runOnUiThread {
                        statusView.text = if (total > 0) {
                            val pct = ((received * 100) / total).toInt().coerceIn(0, 100)
                            "Downloading from URL · $pct%"
                        } else {
                            val mb = String.format(Locale.US, "%.2f MB", received / (1024.0 * 1024.0))
                            "Downloading from URL · $mb"
                        }
                    }
                }
            }
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                cachedFiles = all
                result.onSuccess { saved ->
                    downloadUrlInput.text?.clear()
                    statusView.text = "Downloaded ${saved.displayName}"
                    renderFileViews()
                    if (saved.isApk && autoInstallSwitch.isChecked) {
                        launchInstaller(saved)
                    }
                }.onFailure { err ->
                    statusView.text = "Download failed: ${err.message ?: "check URL and Wi-Fi"}"
                }
            }
        }
    }

    private fun deleteItem(item: SavedApk) {
        worker.execute {
            ApkStore.delete(item)
            val remaining = ApkStore.listSaved(this)
            runOnUiThread {
                cachedFiles = remaining
                statusView.text = "Removed ${item.displayName}"
                renderFileViews()
            }
        }
    }

    private fun selectTab(tab: ActiveTab) {
        activeTab = tab
        updateTabVisuals()
    }

    private fun updateTabVisuals() {
        receiveSection.visibility = if (activeTab == ActiveTab.RECEIVE) View.VISIBLE else View.GONE
        sendSection.visibility = if (activeTab == ActiveTab.SEND) View.VISIBLE else View.GONE
        apksSection.visibility = if (activeTab == ActiveTab.APKS) View.VISIBLE else View.GONE
        otherSection.visibility = if (activeTab == ActiveTab.OTHER) View.VISIBLE else View.GONE

        styleSegmentButton(tabReceiveBtn, activeTab == ActiveTab.RECEIVE)
        styleSegmentButton(tabSendBtn, activeTab == ActiveTab.SEND)
        styleSegmentButton(tabApksBtn, activeTab == ActiveTab.APKS)
        styleSegmentButton(tabOtherBtn, activeTab == ActiveTab.OTHER)
    }

    private fun buildRootView(): ScrollView {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(20), dp(18), dp(20), dp(32))
        }

        // One UI 9+ Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val title = TextView(this).apply {
            text = "Quick Share"
            textSize = 28f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
            letterSpacing = -0.02f
        }

        val subtitle = TextView(this).apply {
            text = "QuickAPK · Offline APKs & Files"
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(title)
        titleCol.addView(subtitle)

        val refreshBtn = createOneUiButton("Refresh", style = BtnStyle.TONAL) {
            updateConnectionBanner()
            if (::quickShareEmulator.isInitialized) {
                quickShareEmulator.reannounce()
            }
            refreshList()
            statusView.text = "Network and Quick Share broadcast refreshed"
        }

        headerRow.addView(titleCol)
        headerRow.addView(refreshBtn)
        container.addView(headerRow)

        // One UI 9+ Quick Share Floating Segmented Switcher (Receive | Send | APKs | Other)
        val segmentBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = squircleBackground(COLOR_SURFACE, 26, strokeColor = COLOR_BORDER)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        tabReceiveBtn = createSegmentTab("Receive") { selectTab(ActiveTab.RECEIVE) }
        tabSendBtn = createSegmentTab("Send") { selectTab(ActiveTab.SEND) }
        tabApksBtn = createSegmentTab("APKs (0)") { selectTab(ActiveTab.APKS) }
        tabOtherBtn = createSegmentTab("Other (0)") { selectTab(ActiveTab.OTHER) }

        segmentBar.addView(tabReceiveBtn)
        segmentBar.addView(tabSendBtn)
        segmentBar.addView(tabApksBtn)
        segmentBar.addView(tabOtherBtn)
        container.addView(segmentBar)

        // Live activity bar
        statusView = TextView(this).apply {
            text = "Ready to receive .apk apps or any other files over Quick Share or Wi-Fi"
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(dp(6), 0, dp(6), dp(14))
        }
        container.addView(statusView)

        // 1. RECEIVE TAB
        receiveSection = buildReceiveSection()
        container.addView(receiveSection)

        // 2. SEND TAB
        sendSection = buildSendSection()
        container.addView(sendSection)

        // 3. APKS TAB
        apksSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        apksContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        apksSection.addView(apksContainer)
        container.addView(apksSection)

        // 4. OTHER FILES TAB
        otherSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        otherContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        otherSection.addView(otherContainer)
        container.addView(otherSection)

        val root = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            addView(container)
        }

        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }
        return root
    }

    private fun buildReceiveSection(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Hero One UI Quick Share Radar Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = squircleBackground(COLOR_SURFACE, 28, strokeColor = COLOR_BORDER)
            setPadding(dp(22), dp(24), dp(22), dp(22))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        radarView = QuickShareRadarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(116)).apply {
                bottomMargin = dp(12)
            }
        }

        val deviceTitle = TextView(this).apply {
            text = "Car Radio"
            textSize = 20f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
            gravity = Gravity.CENTER
        }

        quickShareStatusView = TextView(this).apply {
            text = "Starting Quick Share broadcast..."
            textSize = 13f
            setTextColor(COLOR_ACCENT_SOFT)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }

        val heroHint = TextView(this).apply {
            text = "Connect this radio to your phone's hotspot (no internet needed), then share .apk apps or any file to \"Car Radio\" via Quick Share."
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), dp(16))
        }

        val divider = View(this).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { bottomMargin = dp(14) }
        }

        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val switchLabelCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        switchLabelCol.addView(TextView(this).apply {
            text = "Auto-open installer for APKs"
            textSize = 15f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setTextColor(COLOR_TEXT_PRIMARY)
        })
        switchLabelCol.addView(TextView(this).apply {
            text = "Only launches installer for .apk files; other files save quietly"
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(2), dp(12), 0)
        })

        autoInstallSwitch = Switch(this).apply {
            isChecked = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                trackTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(COLOR_ACCENT, Color.parseColor("#333A4A"))
                )
            }
        }
        switchRow.addView(switchLabelCol)
        switchRow.addView(autoInstallSwitch)

        heroCard.addView(radarView)
        heroCard.addView(deviceTitle)
        heroCard.addView(quickShareStatusView)
        heroCard.addView(heroHint)
        heroCard.addView(divider)
        heroCard.addView(switchRow)
        wrap.addView(heroCard)

        latestFileSlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(latestFileSlot)

        // One UI QR Code & Direct URL Fallback Card
        val fallbackCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = squircleBackground(COLOR_SURFACE, 28, strokeColor = COLOR_BORDER)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val qrTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        receiveQrImageView = ImageView(this).apply {
            background = squircleBackground(Color.WHITE, 18)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(128), dp(128)).apply {
                rightMargin = dp(16)
            }
        }

        val qrMetaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        qrMetaCol.addView(TextView(this).apply {
            text = "Wi-Fi QR & URL Fallback"
            textSize = 16f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
        })

        qrMetaCol.addView(TextView(this).apply {
            text = "Scan the QR code or copy the link below on your phone or radio browser to send or download APKs and other files."
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(6), 0, 0)
        })

        qrTopRow.addView(receiveQrImageView)
        qrTopRow.addView(qrMetaCol)
        fallbackCard.addView(qrTopRow)

        val (receiveUrlBar, receiveUrlText) = buildCopyableUrlBar()
        receiveUrlView = receiveUrlText
        fallbackCard.addView(receiveUrlBar)

        downloadUrlInput = EditText(this).apply {
            hint = "Paste URL to download (.apk, .zip, .mp3…)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 13f
            setSingleLine(true)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = squircleBackground(COLOR_INPUT, 18, strokeColor = COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        urlRow.addView(downloadUrlInput)
        urlRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(10), 1) })
        urlRow.addView(createOneUiButton("Download", style = BtnStyle.PRIMARY) {
            downloadFileFromUrl(downloadUrlInput.text?.toString().orEmpty())
        })

        fallbackCard.addView(urlRow)
        wrap.addView(fallbackCard)
        return wrap
    }

    private fun buildSendSection(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val sendCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = squircleBackground(COLOR_SURFACE, 28, strokeColor = COLOR_BORDER)
            setPadding(dp(22), dp(24), dp(22), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        sendCard.addView(TextView(this).apply {
            text = "Share APKs & Files to Radio"
            textSize = 20f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
            gravity = Gravity.CENTER
        })

        sendCard.addView(TextView(this).apply {
            text = "Pick .apk apps or any other files on this phone so your car radio can download them (and QuickAPK.apk itself) from the URL below."
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(18))
        })

        sendQrImageView = ImageView(this).apply {
            background = squircleBackground(Color.WHITE, 20)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(168)).apply {
                bottomMargin = dp(12)
            }
        }
        sendCard.addView(sendQrImageView)

        val (sendUrlBar, sendUrlText) = buildCopyableUrlBar()
        sendUrlView = sendUrlText
        sendCard.addView(sendUrlBar)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        btnRow.addView(createOneUiButton("Pick .apk", style = BtnStyle.PRIMARY) {
            openFilePicker(apksOnly = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        })
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(10), 1) })
        btnRow.addView(createOneUiButton("Pick Other Files", style = BtnStyle.TONAL) {
            openFilePicker(apksOnly = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        })
        sendCard.addView(btnRow)

        wrap.addView(sendCard)
        return wrap
    }

    private fun buildCopyableUrlBar(): Pair<LinearLayout, TextView> {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = squircleBackground(COLOR_INPUT, 18, strokeColor = COLOR_BORDER)
            setPadding(dp(14), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
            setOnClickListener { copyCurrentUrl() }
        }

        val urlText = TextView(this).apply {
            text = "Starting local server..."
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_ACCENT_SOFT)
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                rightMargin = dp(10)
            }
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this,
                11,
                15,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
        }

        val copyBtn = Button(this).apply {
            text = "Copy"
            isAllCaps = false
            textSize = 12f
            isSingleLine = true
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            minimumHeight = dp(38)
            minHeight = dp(38)
            minimumWidth = 0
            minWidth = 0
            stateListAnimator = null
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = squircleBackground(COLOR_SURFACE_ALT, 14)
            setTextColor(COLOR_TEXT_PRIMARY)
            setOnClickListener { copyCurrentUrl() }
        }

        bar.addView(urlText)
        bar.addView(copyBtn)
        return bar to urlText
    }

    private fun renderFileViews() {
        val apks = cachedFiles.filter { it.isApk }
        val others = cachedFiles.filter { !it.isApk }

        tabApksBtn.text = "APKs (${apks.size})"
        tabOtherBtn.text = "Other (${others.size})"

        // Latest received file preview inside Receive tab
        latestFileSlot.removeAllViews()
        cachedFiles.firstOrNull()?.let { latest ->
            val label = TextView(this).apply {
                text = if (latest.isApk) "Latest APK" else "Latest file"
                textSize = 13f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setTextColor(COLOR_TEXT_SECONDARY)
                setPadding(dp(6), dp(2), dp(6), dp(8))
            }
            latestFileSlot.addView(label)
            latestFileSlot.addView(buildFileCard(latest))
        }

        // APKs tab
        renderCategoryList(
            container = apksContainer,
            items = apks,
            emptyTitle = "No APKs yet",
            emptyHint = "Android apps (.apk) sent via Quick Share, Wi-Fi, or URL will appear here.",
            pickLabel = "Pick .apk from storage",
            apksOnly = true
        )

        // Other files tab
        renderCategoryList(
            container = otherContainer,
            items = others,
            emptyTitle = "No other files yet",
            emptyHint = "Music (.mp3), archives (.zip), photos, PDFs, and other non-APK files appear here.",
            pickLabel = "Pick files from storage",
            apksOnly = false
        )
    }

    private fun renderCategoryList(
        container: LinearLayout,
        items: List<SavedApk>,
        emptyTitle: String,
        emptyHint: String,
        pickLabel: String,
        apksOnly: Boolean,
    ) {
        container.removeAllViews()
        if (items.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = squircleBackground(COLOR_SURFACE, 28, strokeColor = COLOR_BORDER)
                setPadding(dp(24), dp(36), dp(24), dp(36))
            }
            emptyCard.addView(TextView(this).apply {
                text = emptyTitle
                textSize = 17f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setTextColor(COLOR_TEXT_PRIMARY)
                gravity = Gravity.CENTER
            })
            emptyCard.addView(TextView(this).apply {
                text = emptyHint
                textSize = 13f
                setTextColor(COLOR_TEXT_SECONDARY)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(18))
            })
            emptyCard.addView(createOneUiButton(pickLabel, style = BtnStyle.TONAL) {
                openFilePicker(apksOnly = apksOnly)
            })
            container.addView(emptyCard)
            return
        }

        items.forEach { item ->
            container.addView(buildFileCard(item))
        }
    }

    private fun buildFileCard(item: SavedApk): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = squircleBackground(COLOR_SURFACE, 26, strokeColor = COLOR_BORDER)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val badgeBg = if (item.isApk) COLOR_ACCENT_TINT else Color.parseColor("#232038")
        val badgeFg = if (item.isApk) COLOR_ACCENT_SOFT else Color.parseColor("#C4B5FD")

        val badge = TextView(this).apply {
            text = item.extensionBadge
            textSize = 11f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(badgeFg)
            gravity = Gravity.CENTER
            background = squircleBackground(badgeBg, 16)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                rightMargin = dp(14)
            }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        infoCol.addView(TextView(this).apply {
            text = item.displayName
            textSize = 16f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
        })

        val sizeLabel = if (item.sizeBytes < 1024 * 1024) {
            String.format(Locale.US, "%.1f KB", item.sizeBytes / 1024.0)
        } else {
            String.format(Locale.US, "%.2f MB", item.sizeBytes / (1024.0 * 1024.0))
        }
        val metaText = buildString {
            if (item.isApk) {
                append(item.packageName ?: "Android package")
                if (!item.versionName.isNullOrBlank()) {
                    append(" · v${item.versionName}")
                }
            } else {
                append(item.mimeType)
            }
            append(" · $sizeLabel")
        }
        infoCol.addView(TextView(this).apply {
            text = metaText
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(3), 0, 0)
        })

        infoCol.addView(TextView(this).apply {
            text = "SHA-256 · ${item.sha256.take(20)}…"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, dp(2), 0, 0)
        })

        topRow.addView(badge)
        topRow.addView(infoCol)
        card.addView(topRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val primaryLabel = if (item.isApk) "Install" else "Open"
        actionRow.addView(createOneUiButton(primaryLabel, style = BtnStyle.PRIMARY) {
            openOrInstallItem(item)
        })
        actionRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        actionRow.addView(createOneUiButton("Share", style = BtnStyle.TONAL) { shareViaSystem(item) })
        actionRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        actionRow.addView(createOneUiButton("Save", style = BtnStyle.TONAL) { saveToDownloads(item) })
        actionRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        actionRow.addView(createOneUiButton("Delete", style = BtnStyle.DESTRUCTIVE) { deleteItem(item) })

        card.addView(actionRow)
        return card
    }

    private fun createSegmentTab(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(6), 0, dp(6), 0)
        setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        setOnClickListener { onClick() }
    }

    private fun styleSegmentButton(btn: Button, selected: Boolean) {
        btn.background = if (selected) {
            squircleBackground(COLOR_ACCENT, 22)
        } else {
            squircleBackground(Color.TRANSPARENT, 22)
        }
        btn.setTextColor(if (selected) Color.WHITE else COLOR_TEXT_SECONDARY)
    }

    private enum class BtnStyle { PRIMARY, TONAL, DESTRUCTIVE }

    private fun createOneUiButton(
        label: String,
        style: BtnStyle,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        minimumHeight = dp(46)
        minHeight = dp(46)
        stateListAnimator = null
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = when (style) {
            BtnStyle.PRIMARY -> squircleBackground(COLOR_ACCENT, 20)
            BtnStyle.TONAL -> squircleBackground(COLOR_SURFACE_ALT, 20)
            BtnStyle.DESTRUCTIVE -> squircleBackground(Color.parseColor("#2A161A"), 20)
        }
        setTextColor(
            when (style) {
                BtnStyle.PRIMARY -> Color.WHITE
                BtnStyle.TONAL -> COLOR_TEXT_PRIMARY
                BtnStyle.DESTRUCTIVE -> Color.parseColor("#FF7A85")
            }
        )
        setOnClickListener { onClick() }
    }

    private fun squircleBackground(
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class QuickShareRadarView(context: Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * context.resources.displayMetrics.density
            color = Color.parseColor("#2B7FFF")
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1A2B7FFF")
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#2B7FFF")
        }
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }

        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            animator.start()
        }

        fun stopPulse() {
            animator.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxR = minOf(cx, cy) - 4f
            val coreR = maxR * 0.46f

            val wave1R = coreR + (maxR - coreR) * phase
            ringPaint.alpha = ((1f - phase) * 140).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, wave1R, ringPaint)

            val p2 = (phase + 0.5f) % 1f
            val wave2R = coreR + (maxR - coreR) * p2
            ringPaint.alpha = ((1f - p2) * 140).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, wave2R, ringPaint)

            canvas.drawCircle(cx, cy, coreR * 1.18f, haloPaint)
            canvas.drawCircle(cx, cy, coreR, corePaint)

            val s = coreR * 0.36f
            canvas.drawLine(cx - s, cy - s * 0.35f, cx + s, cy - s * 0.35f, glyphPaint)
            canvas.drawLine(cx + s * 0.45f, cy - s * 0.85f, cx + s, cy - s * 0.35f, glyphPaint)
            canvas.drawLine(cx + s * 0.45f, cy + s * 0.15f, cx + s, cy - s * 0.35f, glyphPaint)
            canvas.drawLine(cx + s, cy + s * 0.45f, cx - s, cy + s * 0.45f, glyphPaint)
            canvas.drawLine(cx - s * 0.45f, cy - s * 0.05f, cx - s, cy + s * 0.45f, glyphPaint)
            canvas.drawLine(cx - s * 0.45f, cy + s * 0.95f, cx - s, cy + s * 0.45f, glyphPaint)
        }
    }

    companion object {
        private const val REQ_PICK_FILE = 1001
        private val COLOR_BG = Color.parseColor("#080A0F")
        private val COLOR_SURFACE = Color.parseColor("#151923")
        private val COLOR_SURFACE_ALT = Color.parseColor("#222838")
        private val COLOR_INPUT = Color.parseColor("#0D1017")
        private val COLOR_BORDER = Color.parseColor("#232938")
        private val COLOR_DIVIDER = Color.parseColor("#222836")
        private val COLOR_ACCENT = Color.parseColor("#2B7FFF")
        private val COLOR_ACCENT_SOFT = Color.parseColor("#6EA8FF")
        private val COLOR_ACCENT_TINT = Color.parseColor("#162947")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#F5F7FB")
        private val COLOR_TEXT_SECONDARY = Color.parseColor("#9BA5B8")
        private val COLOR_TEXT_MUTED = Color.parseColor("#6F7A90")
    }
}
