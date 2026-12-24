package com.homecam.app.camera

import com.homecam.core.response.ResponsePolicy
import com.homecam.proto.SettingsSnapshot

/** The siren and the "still watching" reminder: when each may happen, and what it leaves behind. */
class ResponseActions(
    private val settings: () -> SettingsSnapshot,
    private val soundSiren: (seconds: Int) -> Unit,
    private val stopSiren: () -> Unit,
    /** Throws when privacy mode is on. */
    private val refusePrivate: () -> Unit,
    private val record: (detail: String, by: Actor?) -> Unit,
    private val alert: (action: String) -> Unit,
    private val log: (on: Boolean, seconds: Int) -> Unit,
    private val remind: () -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var lastReminderMs = 0L

    fun setSiren(on: Boolean, seconds: Int, by: Actor?) {
        if (on) refusePrivate()
        log(on, seconds)
        if (!on) return stopSiren()
        soundSiren(seconds.takeIf { it > 0 } ?: DEFAULT_SIREN_SECONDS)
        record("siren", by)
        alert("siren")
    }

    fun tick() {
        val current = settings()
        val reminder = current.detectionReminder
        val now = nowMs()
        val due = ResponsePolicy.reminderDue(
            reminder.enabled, current.armed, reminder.intervalMinutes, lastReminderMs, now,
        )
        if (!due) return
        lastReminderMs = now
        remind()
    }

    companion object {
        const val DEFAULT_SIREN_SECONDS = 30
    }
}
