package dev.quickapk.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Owns the Quick Share receiver and the local web page, so a transfer survives screen rotation
 * and leaving the app. Runs until the user taps Stop in the notification.
 */
class TransferService : Service(), TransferHub.Listener {

    private lateinit var notifications: NotificationManager
    private lateinit var server: LocalApkServer
    private lateinit var quickShare: QuickShareEmulator
    private val shownRequests = mutableSetOf<Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannels()
        enterForeground()

        val onReceived = { saved: SavedApk -> TransferHub.postFileSaved(saved, offerInstall = true) }
        quickShare = QuickShareEmulator(
            context = this,
            onStatus = TransferHub::postQuickShareStatus,
            onFileReceived = { saved ->
                TransferHub.postStatus("Received ${saved.displayName} via Quick Share")
                onReceived(saved)
            },
            requestApproval = TransferHub::awaitDecision,
        )
        server = LocalApkServer(
            context = this,
            pin = AccessPin(TransferHub.pin(this)),
            onApkReceived = { saved ->
                TransferHub.postStatus("Received ${saved.displayName} over Wi-Fi")
                onReceived(saved)
            },
            onUploadProgress = { name, received, total ->
                val pct = ((received * 100) / total.coerceAtLeast(1L)).toInt()
                TransferHub.postStatus("Receiving $name · $pct%")
            },
        )
        TransferHub.addListener(this)
        TransferHub.postQuickShareStatus("Starting Quick Share broadcast...")
        quickShare.start()
        TransferHub.setServerPort(server.start())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Required after every startForegroundService call, not just the first one.
        enterForeground()
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_REANNOUNCE -> quickShare.reannounce()
            ACTION_RENEW_PIN -> server.pin = AccessPin(TransferHub.renewPin(this))
                .also { TransferHub.setServerPort(server.port) }
            ACTION_ACCEPT -> TransferHub.decide(intent.getIntExtra(EXTRA_REQUEST_ID, 0), true)
            ACTION_DECLINE -> TransferHub.decide(intent.getIntExtra(EXTRA_REQUEST_ID, 0), false)
        }
        // A background restart may not call startForeground on Android 12+, so do not ask for one.
        return START_NOT_STICKY
    }

    private fun enterForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, ID_RUNNING, buildRunningNotification(), type)
    }

    override fun onDestroy() {
        TransferHub.pendingRequests().forEach { it.decide(false) }
        TransferHub.removeListener(this)
        shownRequests.forEach { notifications.cancel(TAG_REQUEST, it) }
        quickShare.stop()
        server.stop()
        TransferHub.setServerPort(null)
        TransferHub.postQuickShareStatus("Receiver is off — tap Refresh to turn it on.")
        super.onDestroy()
    }

    /** The activity shows its own dialog, so requests become notifications only while it is hidden. */
    override fun onRequestsChanged() {
        val wanted = if (TransferHub.uiVisible) emptyList() else TransferHub.pendingRequests()
        val wantedIds = wanted.map { it.id }.toSet()
        (shownRequests - wantedIds).forEach { notifications.cancel(TAG_REQUEST, it) }
        wanted.filter { it.id !in shownRequests }.forEach {
            notifications.notify(TAG_REQUEST, it.id, buildRequestNotification(it))
        }
        shownRequests.clear()
        shownRequests.addAll(wantedIds)
    }

    override fun onFileSaved(saved: SavedApk, offerInstall: Boolean) {
        if (!offerInstall || TransferHub.uiVisible) return
        val open = Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_SAVED)
            .putExtra(MainActivity.EXTRA_FILE_NAME, saved.file.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Received ${saved.displayName}")
            .setContentText(if (saved.isApk) "Tap to install" else "Tap to open QuickAPK")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(this, saved.file.name.hashCode(), open, PENDING_FLAGS)
            )
            .build()
        notifications.notify(saved.file.name, ID_RECEIVED, notification)
    }

    private fun buildRunningNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_RUNNING)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("QuickAPK is ready to receive")
            .setContentText("Visible to devices on the same Wi-Fi or hotspot")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Stop", serviceIntent(ACTION_STOP, 0))
            .build()

    private fun buildRequestNotification(request: IncomingRequest): Notification =
        NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("${request.senderName} wants to send files")
            .setContentText("PIN ${request.pin} · ${request.fileNames.joinToString()}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent())
            .addAction(0, "Decline", serviceIntent(ACTION_DECLINE, request.id))
            .addAction(0, "Accept", serviceIntent(ACTION_ACCEPT, request.id))
            .build()

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PENDING_FLAGS
    )

    private fun serviceIntent(action: String, requestId: Int): PendingIntent = PendingIntent.getService(
        this,
        requestId,
        Intent(this, TransferService::class.java)
            .setAction(action)
            .putExtra(EXTRA_REQUEST_ID, requestId),
        PENDING_FLAGS
    )

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_RUNNING, "Receiver running", NotificationManager.IMPORTANCE_LOW)
        )
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Incoming files", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    companion object {
        const val ACTION_REANNOUNCE = "dev.quickapk.receiver.REANNOUNCE"
        const val ACTION_RENEW_PIN = "dev.quickapk.receiver.RENEW_PIN"
        const val ACTION_STOP = "dev.quickapk.receiver.STOP"
        const val ACTION_ACCEPT = "dev.quickapk.receiver.ACCEPT"
        const val ACTION_DECLINE = "dev.quickapk.receiver.DECLINE"
        const val EXTRA_REQUEST_ID = "request_id"

        private const val CHANNEL_RUNNING = "running"
        private const val CHANNEL_ALERTS = "alerts"
        private const val TAG_REQUEST = "request"
        private const val ID_RUNNING = 1
        private const val ID_RECEIVED = 2
        private const val PENDING_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /** Call only while the app is visible; Android 12+ refuses it from the background. */
        fun start(context: Context, action: String? = null) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TransferService::class.java).setAction(action)
            )
        }
    }
}
