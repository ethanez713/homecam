package com.homecam.core.signaling

/**
 * Bounds how many connections the signaling port will hold open, in total and per source
 * address, so a peer that can reach the port cannot park thousands of half-open sessions on
 * a phone that is also encoding video. Limits are generous for a household: a viewer that
 * reconnects while its old socket is still waiting out the lost-connection timeout holds two.
 *
 * A slot is held for as long as the connection says it is open, so there is nothing to hand
 * back and no way to forget to.
 */
class ConnectionLimiter(
    private val maxTotal: Int = MAX_TOTAL,
    private val maxPerAddress: Int = MAX_PER_ADDRESS,
) {
    private class Held(val address: String, val isOpen: () -> Boolean)

    private val held = mutableListOf<Held>()

    @Synchronized
    fun tryAdmit(address: String, isOpen: () -> Boolean): Boolean {
        held.removeAll { !it.isOpen() }
        if (held.size >= maxTotal || held.count { it.address == address } >= maxPerAddress) return false
        held += Held(address, isOpen)
        return true
    }

    companion object {
        const val MAX_TOTAL = 12
        const val MAX_PER_ADDRESS = 4
    }
}

/**
 * Turns a stream of identical refusals into one audit row per window, with the count of
 * the ones that were not written, so a flood neither grows the log without bound nor buries
 * the one rejection that matters. The first refusal in a window is always recorded at once.
 */
class RejectionCoalescer(private val windowMs: Long = WINDOW_MS) {

    sealed interface Decision {
        data object Record : Decision

        /** [startsWindow] is true for the first suppression, which is when the summary must be scheduled. */
        data class Suppress(val startsWindow: Boolean) : Decision
    }

    private class Window(var openedAtMs: Long, var suppressed: Int)

    private val windows = mutableMapOf<String, Window>()

    @Synchronized
    fun onReject(key: String, nowMs: Long): Decision {
        val window = windows[key]
        if (window == null || nowMs - window.openedAtMs >= windowMs) {
            // One with refusals still to report is kept until its summary is taken.
            windows.values.removeIf { it.suppressed == 0 && nowMs - it.openedAtMs >= windowMs }
            windows[key] = Window(nowMs, 0)
            return Decision.Record
        }
        window.suppressed++
        return Decision.Suppress(startsWindow = window.suppressed == 1)
    }

    /** The number of refusals suppressed under [key], clearing it; zero when nothing was. */
    @Synchronized
    fun takeSuppressed(key: String): Int {
        val window = windows[key] ?: return 0
        val count = window.suppressed
        windows.remove(key)
        return count
    }

    @get:Synchronized
    internal val openWindows: Int get() = windows.size

    val windowDurationMs: Long get() = windowMs

    companion object {
        const val WINDOW_MS = 60_000L
    }
}
