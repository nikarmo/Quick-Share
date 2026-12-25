package dev.quickapk.receiver

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppUpdaterTest {
    @Test
    fun `only a newer build from the project page is offered`() {
        val url = "https://nikarmo.github.io/Quick-Share/QuickAPK-110.apk"
        assertEquals(AppUpdateInfo(110, "1.0.0+b10", url), AppUpdater.newerThan(109, 110, "1.0.0+b10", "QuickAPK-110.apk"))
        assertNull(AppUpdater.newerThan(110, 110, "1.0.0+b10", "QuickAPK-110.apk"))
        assertNull(AppUpdater.newerThan(111, 110, "1.0.0+b10", "QuickAPK-110.apk"))
        for (name in listOf("https://example.com/a.apk", "../QuickAPK-110.apk", "QuickAPK-110.apk?x")) {
            assertThrows(IOException::class.java) { AppUpdater.newerThan(109, 110, "x", name) }
        }
    }

    @Test
    fun `only connection problems blame the connection`() {
        val target = File(System.getProperty("java.io.tmpdir"), "unused.apk")
        fun stepFor(url: String) = AppUpdater.failedStep(
            assertThrows(IOException::class.java) { AppUpdater.downloadTo(url, target) {} }
        )
        serve("404 Not Found", 0, ByteArray(0)) { assertEquals(UpdateStep.CHECK_FAILED, stepFor(it)) }
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(UpdateStep.OFFLINE, stepFor("http://127.0.0.1:$closedPort/a.apk"))
    }

    @Test
    fun `only a complete download gets its final name`() {
        val dir = Files.createTempDirectory("updates").toFile()
        val target = File(dir, "QuickAPK-110.apk")
        val body = ByteArray(600_000) { (it % 251).toByte() }
        try {
            serve("200 OK", body.size + 1, body) { url ->
                assertThrows(IOException::class.java) { AppUpdater.downloadTo(url, target) {} }
            }
            assertFalse(target.exists())

            val percents = mutableListOf<Int>()
            serve("200 OK", body.size, body) { url -> AppUpdater.downloadTo(url, target) { percents.add(it) } }
            assertArrayEquals(body, target.readBytes())
            assertEquals(100, percents.last())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun serve(status: String, length: Int, body: ByteArray, use: (String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    @Suppress("ControlFlowWithEmptyBody")
                    while (!reader.readLine().isNullOrEmpty()) {}
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
            use("http://127.0.0.1:${server.localPort}/a.apk")
        }
    }
}
