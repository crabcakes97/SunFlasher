// FelScan.kt — continuous FEL device scan engine (pure logic, no
// Android deps, JVM-tested). Polls the USB bus until a FEL device
// (1f3a:efe8) shows up, the timeout runs out, or the caller cancels.
// Moto Flasher's BROM catch does the same shape of loop (60 s
// deadline, 200 ms polls in BromUi.connectSession); FEL entry on a
// tablet is slower fiddling (hold key + plug in), so the default
// window here is 120 s at 700 ms polls.
//
// The engine only knows about [Dev] rows; MainActivity maps
// RootUsb.UsbDev into them. Every USB device seen during the scan
// is reported through onDeviceSeen — changes only, never the same
// device twice in a row — so the log shows if the tablet
// enumerates under an unexpected VID:PID without spamming a line
// per poll.
package com.cronch.sunflasher

object FelScan {

    const val DEFAULT_TIMEOUT_MS = 120_000L
    const val DEFAULT_POLL_MS = 700L

    /** One USB device row, as the scan sees it. */
    data class Dev(
        val node: String,
        val vid: Int,
        val pid: Int,
        val product: String?,
        val manufacturer: String?,
    ) {
        /** Identity for change detection: same node + ids = same device. */
        val key: String get() = "$node|${"%04x:%04x".format(vid, pid)}"
    }

    enum class Outcome { FOUND, TIMEOUT, CANCELLED }

    /**
     * Run the poll loop on the CALLER's thread (blocking). Returns
     * the outcome; [onFound] fires with the FEL device rows on
     * FOUND. [onTick] fires once per poll with elapsed/remaining
     * milliseconds (remaining clamped at 0). [onDeviceSeen] fires
     * once per newly-appeared USB device (any VID:PID).
     *
     * [nowMs] and [sleep] are injectable for tests. Cancellation is
     * polled via [isCancelled] at the top of every iteration and
     * after every sleep, so a cancel lands within one poll interval.
     */
    fun poll(
        listFel: () -> List<Dev>,
        listAll: () -> List<Dev>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        nowMs: () -> Long = { System.currentTimeMillis() },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        isCancelled: () -> Boolean = { false },
        onTick: (elapsedMs: Long, remainingMs: Long) -> Unit = { _, _ -> },
        onDeviceSeen: (Dev) -> Unit = {},
        onFound: (List<Dev>) -> Unit = {},
    ): Outcome {
        val start = nowMs()
        val deadline = start + timeoutMs
        var present = HashSet<String>()
        while (true) {
            if (isCancelled()) return Outcome.CANCELLED

            // Report newly-appeared devices (any VID:PID), once each.
            val all = try { listAll() } catch (_: Exception) { emptyList() }
            val nowPresent = HashSet<String>()
            for (d in all) {
                nowPresent += d.key
                if (d.key !in present) onDeviceSeen(d)
            }
            present = nowPresent

            val fel = try { listFel() } catch (_: Exception) { emptyList() }
            if (fel.isNotEmpty()) {
                onFound(fel)
                return Outcome.FOUND
            }

            val now = nowMs()
            onTick(now - start, maxOf(0L, deadline - now))
            if (now >= deadline) return Outcome.TIMEOUT

            // Sleep one poll interval, but never past the deadline.
            sleep(minOf(pollMs, deadline - now))
            if (isCancelled()) return Outcome.CANCELLED
        }
    }
}
