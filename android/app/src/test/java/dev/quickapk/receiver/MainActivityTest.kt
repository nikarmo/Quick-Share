package dev.quickapk.receiver

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    private val app = RuntimeEnvironment.getApplication()
    private val network = Executors.newSingleThreadExecutor()
    private val service = Robolectric.buildService(TransferService::class.java).create()
    private val notifications =
        shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)

    @After
    fun tearDown() {
        if (TransferHub.serverPort != null) service.destroy()
        network.shutdownNow()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out" }
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun ask() = network.submit<Boolean> {
        TransferHub.awaitDecision(IncomingRequest("Test Phone", "1234", listOf("a.apk"), 10)) {}
    }

    @Test
    fun `a request asks in a dialog that survives rotation`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        val answer = ask()
        waitUntil { ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true }
        val before = ShadowAlertDialog.getLatestAlertDialog()
        val port = TransferHub.serverPort

        activity.recreate()
        waitUntil { ShadowAlertDialog.getLatestAlertDialog().let { it !== before && it.isShowing } }
        assertFalse(answer.isDone)
        assertEquals("server keeps running", port, TransferHub.serverPort)

        ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(answer.get(5, TimeUnit.SECONDS))
        activity.pause().stop().destroy()
    }

    @Test
    fun `a request becomes a notification while the app is hidden`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity.pause().stop()
        val answer = ask()
        waitUntil { TransferHub.pendingRequests().isNotEmpty() && notifications.activeNotifications.size == 2 }
        assertNull(ShadowAlertDialog.getLatestAlertDialog())

        val id = TransferHub.pendingRequests().single().id
        val accept = Intent(TransferService.ACTION_ACCEPT).putExtra(TransferService.EXTRA_REQUEST_ID, id)
        service.get().onStartCommand(accept, 0, 1)
        assertTrue(answer.get(5, TimeUnit.SECONDS))
        waitUntil { notifications.activeNotifications.size == 1 }
        activity.destroy()
    }

    @Test
    fun `stopping the receiver declines what is pending`() {
        val answer = ask()
        waitUntil { TransferHub.pendingRequests().isNotEmpty() }
        assertNotNull(TransferHub.serverPort)
        service.destroy()
        assertFalse(answer.get(5, TimeUnit.SECONDS))
        assertNull(TransferHub.serverPort)
    }
}
