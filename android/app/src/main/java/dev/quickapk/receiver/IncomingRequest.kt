package dev.quickapk.receiver

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A Quick Share transfer that waits for the user to accept or decline it. */
class IncomingRequest(
    val senderName: String,
    val pin: String,
    val fileNames: List<String>,
    val totalBytes: Long,
) {
    val id: Int = nextId.incrementAndGet()

    private val decision = AtomicReference<Boolean?>(null)
    private val decided = CountDownLatch(1)

    /** The first decision wins; later ones are ignored. */
    fun decide(accept: Boolean) {
        if (decision.compareAndSet(null, accept)) decided.countDown()
    }

    /**
     * Blocks until the user decides or [timeoutMs] passes, which counts as declined.
     * [onTick] runs every [tickMs] so the caller can keep the connection alive.
     */
    fun await(timeoutMs: Long, tickMs: Long, onTick: () -> Unit): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!decided.await(tickMs, TimeUnit.MILLISECONDS)) {
            if (System.nanoTime() >= deadline) {
                decide(false)
                break
            }
            onTick()
        }
        return decision.get() == true
    }

    private companion object {
        val nextId = AtomicInteger(0)
    }
}
