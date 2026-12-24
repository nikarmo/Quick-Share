package dev.quickapk.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessPinTest {
    private var now = 0L
    private val pin = AccessPin("123456") { now }

    @Test
    fun `locks out an address after repeated wrong guesses, then recovers`() {
        repeat(AccessPin.MAX_FAILURES) {
            assertEquals(AccessPin.Result.WRONG, pin.check("000000", "a"))
        }
        assertEquals(AccessPin.Result.LOCKED, pin.check("123456", "a"))
        assertEquals("other devices are unaffected", AccessPin.Result.OK, pin.check("123456", "b"))
        now += AccessPin.LOCKOUT_MS
        assertEquals(AccessPin.Result.OK, pin.check("123456", "a"))
    }

    @Test
    fun `a missing PIN is refused but is not a guess`() {
        repeat(AccessPin.MAX_FAILURES * 2) {
            assertEquals(AccessPin.Result.WRONG, pin.check(null, "a"))
        }
        assertEquals(AccessPin.Result.OK, pin.check("123456", "a"))
    }

    @Test
    fun `generated PINs have six digits`() {
        repeat(200) { assertTrue(AccessPin.generate().matches(Regex("\\d{6}"))) }
    }
}
