package dev.quickapk.receiver

import android.content.Context
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LocalApkServerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val halfway = CountDownLatch(1)
    private lateinit var server: LocalApkServer
    private var port = 0

    @Before
    fun setUp() {
        server = LocalApkServer(context, AccessPin("123456"), {}, { _, _, _ -> halfway.countDown() })
        port = server.start()
    }

    @After
    fun tearDown() = server.stop()

    @Test
    fun `stored files need the PIN, the page and installer do not`() {
        assertEquals(200, status("/"))
        assertEquals(401, status("/api/files"))
        assertEquals(401, status("/api/files?pin=000000"))
        assertEquals(401, status("/download/x"))
        assertEquals(200, status("/api/files?pin=123456"))
    }

    @Test
    fun `upload without the PIN stores nothing`() {
        assertEquals(401, upload("/upload?name=a.txt", "hello"))
        assertTrue(ApkStore.listSaved(context).isEmpty())
    }

    @Test
    fun `with the PIN turned off only other websites are refused`() {
        server.pin = null
        assertEquals(200, status("/api/files"))
        assertEquals(403, rawStatus("Origin: https://example.com"))
        assertEquals(200, rawStatus("Origin: http://127.0.0.1:$port"))
    }

    /** HttpURLConnection does not let callers set Origin. */
    private fun rawStatus(header: String): Int = Socket("127.0.0.1", port).use { socket ->
        socket.getOutputStream().write(
            "GET /api/files HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n$header\r\n\r\n".toByteArray()
        )
        socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
    }

    @Test
    fun `an uploaded file can be downloaded again`() {
        assertEquals(200, upload("/upload?name=a.txt&pin=123456", "hello"))
        val saved = ApkStore.listSaved(context).single()
        assertEquals("a.txt", saved.displayName)
        val body = URL("http://127.0.0.1:$port/download/${saved.file.name}?pin=123456").readText()
        assertEquals("hello", body)
    }

    @Test
    fun `a file is not listed until the upload is complete, nor when it is cut off`() {
        val size = 600 * 1024
        val socket = Socket("127.0.0.1", port)
        socket.getOutputStream().apply {
            write("POST /upload?name=big.apk&pin=123456 HTTP/1.1\r\nContent-Length: $size\r\n\r\n".toByteArray())
            write(ByteArray(size / 2))
            flush()
        }
        assertTrue(halfway.await(5, TimeUnit.SECONDS))
        assertTrue(ApkStore.listSaved(context).isEmpty())

        socket.shutdownOutput()
        val reply = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        socket.close()
        assertTrue(reply, reply.startsWith("HTTP/1.1 400"))
        assertTrue(ApkStore.listSaved(context).isEmpty())
        assertFalse(context.filesDir.walk().any { it.name.endsWith("big.apk") })
    }

    private fun open(path: String) = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
    private fun status(path: String) = open(path).responseCode
    private fun upload(path: String, body: String) = open(path).run {
        requestMethod = "POST"
        doOutput = true
        outputStream.use { it.write(body.toByteArray()) }
        responseCode
    }
}
