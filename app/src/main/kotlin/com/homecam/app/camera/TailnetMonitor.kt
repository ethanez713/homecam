package com.homecam.app.camera

import android.content.Context
import com.homecam.app.AppGraph
import com.homecam.app.net.Tailnet
import com.homecam.core.health.TailnetAlert
import com.homecam.core.health.TailnetAlertPolicy

/**
 * Reads the camera phone's own Tailscale and feeds [TailnetAlertPolicy]. A reading of
 * unknown skips the sample. The policy's seen and announced-down flags are stored in a private
 * preferences file.
 */
class TailnetMonitor(
    private val graph: AppGraph,
    private val onAlert: (TailnetAlert) -> Unit,
) {
    private val prefs = graph.state.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var storedSeen = prefs.getBoolean(KEY_SEEN, false)
    private var storedAnnouncedDown = prefs.getBoolean(KEY_ANNOUNCED_DOWN, false)
    private val policy = TailnetAlertPolicy(seen = storedSeen, announcedDown = storedAnnouncedDown)
    private var reportedPresent: Boolean? = null

    fun sample() {
        val present = Tailnet.present() ?: return
        if (reportedPresent != present) {
            reportedPresent = present
            graph.diagnostics.tailnet(present)
        }
        val alert = policy.onSample(present, System.currentTimeMillis())
        persist()
        if (alert != null) onAlert(alert)
    }

    private fun persist() {
        if (policy.seen == storedSeen && policy.announcedDown == storedAnnouncedDown) return
        // commit, not apply: a kill before this is on disk would repeat an outage.
        val written = prefs.edit()
            .putBoolean(KEY_SEEN, policy.seen)
            .putBoolean(KEY_ANNOUNCED_DOWN, policy.announcedDown)
            .commit()
        if (!written) return
        storedSeen = policy.seen
        storedAnnouncedDown = policy.announcedDown
    }

    private companion object {
        const val PREFS = "homecam.tailnet"
        const val KEY_SEEN = "seen"
        const val KEY_ANNOUNCED_DOWN = "announced_down"
    }
}
