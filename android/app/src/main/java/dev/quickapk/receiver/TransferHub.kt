package dev.quickapk.receiver

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Process-wide link between [TransferService], which owns the network receivers, and whichever
 * [MainActivity] instance is on screen. Listeners are always called on the main thread.
 */
object TransferHub {

    interface Listener {
        fun onStatusChanged() {}
        fun onReceiverStateChanged() {}
        fun onRequestsChanged() {}
        fun onUpdateStateChanged() {}
        /** [saved] is already stored. [offerInstall] is true when it just arrived from outside. */
        fun onFileSaved(saved: SavedApk, offerInstall: Boolean) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()
    private val requests = LinkedHashMap<Int, IncomingRequest>()

    /** Imports and URL downloads run here so they outlive the activity that started them. */
    private val transfers = Executors.newSingleThreadExecutor()

    @Volatile
    var status: String = "Ready to receive .apk apps or any other files over Quick Share or Wi-Fi"
        private set

    @Volatile
    var quickShareStatus: String = "Starting Quick Share broadcast..."
        private set

    /** Port of the local web page, or null while the receiver is stopped. */
    @Volatile
    var serverPort: Int? = null
        private set

    /** Main thread only. */
    var uiVisible: Boolean = false
        set(value) {
            field = value
            notifyListeners { onRequestsChanged() }
        }

    fun addListener(listener: Listener) = listeners.add(listener)
    fun removeListener(listener: Listener) = listeners.remove(listener)

    fun postStatus(text: String) {
        status = text
        notifyListeners { onStatusChanged() }
    }

    fun postQuickShareStatus(text: String) {
        quickShareStatus = text
        notifyListeners { onStatusChanged() }
    }

    fun setServerPort(port: Int?) {
        serverPort = port
        notifyListeners { onReceiverStateChanged() }
    }

    fun postFileSaved(saved: SavedApk, offerInstall: Boolean) =
        notifyListeners { onFileSaved(saved, offerInstall) }

    fun notifyUpdateStateChanged() = notifyListeners { onUpdateStateChanged() }

    fun pendingRequests(): List<IncomingRequest> = synchronized(requests) { requests.values.toList() }

    fun decide(requestId: Int, accept: Boolean) {
        synchronized(requests) { requests[requestId] }?.decide(accept)
    }

    /** Shows [request] to the user and blocks the calling network thread until it is settled. */
    fun awaitDecision(request: IncomingRequest, onTick: () -> Unit): Boolean {
        synchronized(requests) { requests[request.id] = request }
        notifyListeners { onRequestsChanged() }
        try {
            return request.await(REQUEST_TIMEOUT_MS, KEEP_ALIVE_MS, onTick)
        } finally {
            // Also reached when onTick finds that the sender is gone.
            synchronized(requests) { requests.remove(request.id) }
            notifyListeners { onRequestsChanged() }
        }
    }

    fun runTransfer(block: () -> Unit) = transfers.execute(block)

    /** PIN for the web page, or null when the user turned it off. */
    fun pin(context: Context): String? {
        if (!isPinRequired(context)) return null
        val prefs = prefs(context)
        return prefs.getString(KEY_PIN, null) ?: renewPin(context)
    }

    fun isPinRequired(context: Context): Boolean = prefs(context).getBoolean(KEY_PIN_REQUIRED, true)

    fun setPinRequired(context: Context, required: Boolean) =
        prefs(context).edit().putBoolean(KEY_PIN_REQUIRED, required).apply()

    fun renewPin(context: Context): String =
        AccessPin.generate().also { prefs(context).edit().putString(KEY_PIN, it).apply() }

    fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("quickapk", Context.MODE_PRIVATE)

    private fun notifyListeners(block: Listener.() -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listeners.toList().forEach { it.block() }
        } else {
            main.post { listeners.toList().forEach { it.block() } }
        }
    }

    private const val KEY_PIN = "web_pin"
    private const val KEY_PIN_REQUIRED = "web_pin_required"
    private const val REQUEST_TIMEOUT_MS = 60_000L
    private const val KEEP_ALIVE_MS = 5_000L
}
