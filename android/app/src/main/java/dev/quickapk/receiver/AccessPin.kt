package dev.quickapk.receiver

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/** Guards the local web page: a 6-digit PIN with a per-address lockout against guessing. */
class AccessPin(
    val value: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Result { OK, WRONG, LOCKED }

    private class Failures(var count: Int = 0, var lockedUntil: Long = 0L)

    private val failures = HashMap<String, Failures>()

    @Synchronized
    fun check(candidate: String?, remoteAddress: String): Result {
        val now = clock()
        val entry = failures[remoteAddress]
        if (entry != null && now < entry.lockedUntil) return Result.LOCKED
        // Opening the page without a PIN is not a guess, so it does not count.
        if (candidate.isNullOrEmpty()) return Result.WRONG
        if (MessageDigest.isEqual(candidate.toByteArray(), value.toByteArray())) {
            failures.remove(remoteAddress)
            return Result.OK
        }
        val updated = entry ?: Failures().also { failures[remoteAddress] = it }
        updated.count += 1
        if (updated.count >= MAX_FAILURES) {
            updated.count = 0
            updated.lockedUntil = now + LOCKOUT_MS
        }
        return Result.WRONG
    }

    companion object {
        const val MAX_FAILURES = 5
        const val LOCKOUT_MS = 60_000L

        fun generate(): String = String.format(Locale.US, "%06d", SecureRandom().nextInt(1_000_000))
    }
}
