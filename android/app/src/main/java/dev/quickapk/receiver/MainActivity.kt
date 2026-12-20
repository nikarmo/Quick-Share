package dev.quickapk.receiver

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var statusView: TextView
    private lateinit var listContainer: LinearLayout
    private var pendingInstallAfterPermission: SavedApk? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRootView())
        refreshList()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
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
            importUris(uris.distinct(), autoInstallFirst = false)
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
        importUris(uris, autoInstallFirst = false)
    }

    private fun importUris(uris: List<Uri>, autoInstallFirst: Boolean) {
        statusView.text = "Receiving ${uris.size} APK file(s)..."
        worker.execute {
            val saved = uris.mapNotNull { uri ->
                runCatching { ApkStore.importFromUri(this, uri) }.getOrNull()
            }
            val all = ApkStore.listSaved(this)
            runOnUiThread {
                if (saved.isEmpty()) {
                    statusView.text = "Could not read incoming APK."
                } else {
                    statusView.text = if (saved.size == 1) {
                        "Received ${saved.first().displayName}"
                    } else {
                        "Received ${saved.size} APKs"
                    }
                    if (autoInstallFirst) {
                        launchInstaller(saved.first())
                    }
                }
                renderList(all)
            }
        }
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

    private fun shareViaQuickShare(apk: SavedApk) {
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
            text = "Offline Quick Share APK receiver for Android 13+"
            textSize = 14f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, dp(16))
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(16))
        }

        val pickButton = createButton("Pick .apk", primary = true) { openApkPicker() }
        val refreshButton = createButton("Refresh", primary = false) { refreshList() }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), 1)
        }
        actionRow.addView(pickButton)
        actionRow.addView(spacer)
        actionRow.addView(refreshButton)

        statusView = TextView(this).apply {
            text = "Send an .apk via Quick Share or tap Pick .apk."
            textSize = 13f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(14))
        }

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        container.addView(title)
        container.addView(subtitle)
        container.addView(actionRow)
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
                text = "No received APKs yet.\n\nShare any .apk via Quick Share and choose QuickAPK, or tap Pick .apk to load from Downloads/Quick Share."
                textSize = 14f
                setTextColor(Color.parseColor("#64748B"))
                background = cardBackground()
                setPadding(dp(16), dp(20), dp(16), dp(20))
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

            val sizeMb = String.format("%.2f MB", apk.sizeBytes / (1024.0 * 1024.0))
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
            row1.addView(createButton("Quick Share", primary = false) { shareViaQuickShare(apk) })

            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            row2.addView(createButton("Save Copy", primary = false) { saveToDownloads(apk) })
            row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            row2.addView(createButton("Delete", primary = false, destructive = true) { deleteApk(apk) })

            card.addView(nameView)
            card.addView(metaView)
            card.addView(hashView)
            card.addView(row1)
            card.addView(row2)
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
        minimumHeight = dp(44)
        minHeight = dp(44)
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
