package dev.quickapk.receiver

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ApkStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `files with the same name get separate targets`() {
        val a = ApkStore.createIncomingFile(context, "app-debug.apk")
        val b = ApkStore.createIncomingFile(context, "app-debug.apk")
        assertNotEquals(a, b)
    }

    @Test
    fun `hash is remembered on disk and dropped with the file`() {
        val incoming = ApkStore.createIncomingFile(context, "a.txt").apply { writeText("abc") }
        assertTrue(ApkStore.listSaved(context).isEmpty())
        val saved = ApkStore.commitIncoming(context, incoming)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", saved.sha256)
        assertEquals(listOf(saved), ApkStore.listSaved(context))

        val prefs = context.getSharedPreferences("sha256_cache", Context.MODE_PRIVATE)
        assertTrue(prefs.getString(saved.file.name, "")!!.endsWith(saved.sha256))
        ApkStore.delete(context, saved)
        assertTrue(prefs.all.isEmpty())
        assertTrue(ApkStore.listSaved(context).isEmpty())
    }
}
