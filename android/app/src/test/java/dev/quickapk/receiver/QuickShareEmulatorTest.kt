package dev.quickapk.receiver

import android.content.Context
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class QuickShareEmulatorTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val received = LinkedBlockingQueue<SavedApk>()
    private val requests = LinkedBlockingQueue<IncomingRequest>()
    private val senderGone = LinkedBlockingQueue<Boolean>()
    private val emulator = QuickShareEmulator(
        context = context,
        onStatus = {},
        onFileReceived = { received.add(it) },
        requestApproval = { request, keepAlive ->
            requests.add(request)
            try {
                request.await(timeoutMs = 10_000, tickMs = 50, onTick = keepAlive)
            } catch (e: Exception) {
                senderGone.add(true)
                throw e
            }
        },
    )

    @After
    fun tearDown() = emulator.stop()

    private fun connect(): QuickShareSender {
        emulator.start()
        return QuickShareSender(emulator.port!!)
    }

    private fun nextRequest() = requests.poll(5, TimeUnit.SECONDS)!!

    @Test
    fun `an accepted file is stored`() = connect().use { sender ->
        sender.offer(7, "app.txt", 5)
        val request = nextRequest()
        assertEquals("Test Phone", request.senderName)
        assertEquals(listOf("app.txt"), request.fileNames)
        assertEquals(5L, request.totalBytes)

        Thread.sleep(300)
        request.decide(true)
        assertEquals(1, sender.awaitAnswer())
        assertTrue("connection is kept alive while the user decides", sender.keepAlives > 0)

        sender.sendFile(7, 5, "hello".toByteArray())
        val saved = received.poll(5, TimeUnit.SECONDS)
        assertNotNull(saved)
        assertEquals("hello", saved!!.file.readText())
    }

    @Test
    fun `a declined file is not stored even if the sender pushes it anyway`() = connect().use { sender ->
        sender.offer(7, "app.txt", 5)
        nextRequest().decide(false)
        assertEquals(2, sender.awaitAnswer())
        sender.sendFile(7, 5, "hello".toByteArray())
        assertNull(received.poll(500, TimeUnit.MILLISECONDS))
        assertTrue(ApkStore.listSaved(context).isEmpty())
    }

    @Test
    fun `a file shorter than announced is discarded`() = connect().use { sender ->
        sender.offer(7, "app.txt", 500)
        nextRequest().decide(true)
        assertEquals(1, sender.awaitAnswer())
        sender.sendFile(7, 500, "hello".toByteArray())
        assertNull(received.poll(500, TimeUnit.MILLISECONDS))
        assertTrue(ApkStore.listSaved(context).isEmpty())
    }

    @Test
    fun `the request ends when the sender disconnects`() {
        val sender = connect()
        sender.offer(7, "app.txt", 5)
        nextRequest()
        sender.close()
        assertNotNull(senderGone.poll(5, TimeUnit.SECONDS))
    }
}
