package com.homecam.app.camera

import android.content.Context
import android.util.Log
import com.homecam.app.data.ClipStore
import com.homecam.core.diagnostics.DiagnosticsLines
import com.homecam.core.diagnostics.DiagnosticsLog
import com.homecam.core.diagnostics.PeerPath
import com.homecam.core.diagnostics.RefusalLogLimiter
import com.homecam.core.health.Axis
import com.homecam.core.health.Cap
import com.homecam.core.health.HealthAlertLabels
import com.homecam.core.health.HealthSample
import com.homecam.core.health.HealthState
import com.homecam.core.health.Level
import com.homecam.core.health.ThermalStatus
import com.homecam.core.retention.PrunePlan
import com.homecam.proto.RecordingMode
import com.homecam.proto.RuntimeStatus
import org.json.JSONObject
import java.io.File

/**
 * A persistent, restart-surviving diagnostics log for the camera role, for finding out why a
 * camera that ran unattended stopped or missed something. logcat is a ring buffer that wraps
 * long before a day is out and does not survive the process being killed, which is precisely
 * the failure worth explaining; so the events that would explain it are appended as JSON lines to app-private storage instead, where they outlive the run.
 *
 * Each line carries a per-process [run] id, so two `service_start` lines with different run
 * ids and no reboot between them means the process was killed and restarted — and the
 * `prev_run_unclean` flag on a start says so outright, since a clean stop writes a
 * `service_stop` and a kill does not.
 *
 * One wide event per interesting occurrence, shape not content, capped so it cannot grow
 * without bound. Apart from that flag nothing here is read at runtime: it is pulled off the
 * phone and read with `tools/observe.py`.
 */
class CameraDiagnostics(context: Context, directory: File = File(context.filesDir, "diagnostics")) {

    private val dir = directory.apply { mkdirs() }
    private val file = File(dir, "camera.jsonl")
    private val log = DiagnosticsLog(file) { Log.w(TAG, "diagnostics write failed", it) }
    private val refusalLog = RefusalLogLimiter()

    val run: String = DiagnosticsLines.newRunId()

    fun start(reason: String, sirenInterrupted: Boolean = false, beforeUnlock: Boolean = false) = event("service_start") {
        put("reason", reason)
        put("before_unlock", beforeUnlock)
        put("prev_run_unclean", lastRunWasKilled())
        put("siren_interrupted", sirenInterrupted)
    }

    fun stop(reason: String) = event("service_stop") { put("reason", reason) }

    /** [gapMs] is the wall-clock gap since the previous segment ended — a large one is a hole in the record. */
    fun segment(
        id: String,
        durationMs: Int,
        sizeBytes: Long,
        gapMs: Long,
        cap: Cap,
        effectiveMode: RecordingMode,
    ) = event("segment") {
        put("id", id)
        put("duration_ms", durationMs)
        put("size_bytes", sizeBytes)
        put("gap_ms", gapMs)
        put("cap", cap.name.lowercase())
        put("effective_mode", effectiveMode.name)
    }

    fun clipsSealed(moved: ClipStore.Sealed) = event("clips_sealed") {
        put("clips", moved.clips)
        put("bytes", moved.bytes)
        put("failed", moved.failed)
    }

    fun prune(plan: PrunePlan) = event("prune") {
        put("deleted", plan.delete.size)
        put("freed_bytes", plan.delete.sumOf { it.sizeBytes })
        put("free_after_bytes", plan.freeBytesAfter)
        put("floor_bytes", plan.minFreeBytes)
        put("floor_held", plan.freeFloorHeld)
        put("pinned_bytes", plan.pinnedBytes)
        put("pinned_near_ceiling", plan.pinnedNearCeiling)
    }

    fun heartbeat(
        status: RuntimeStatus,
        recording: Boolean,
        mode: String,
        batteryPausePct: Int,
        chargeCounterUah: Long,
    ) = event("heartbeat") {
        put("uptime_ms", status.uptimeMs)
        put("free_bytes", status.freeBytes)
        put("clip_bytes", status.clipBytes)
        put("battery_pct", status.batteryPercent)
        put("battery_temp_c", status.batteryTempC)
        put("charging", status.charging)
        put("thermal_throttled", status.thermalThrottled)
        put("capture_fps", status.captureFps)
        put("detector_fps", status.detectorFps)
        put("recording", recording)
        put("mode", mode)
        put("thermal_status", status.thermalStatus.name.removePrefix("THERMAL_").lowercase())
        if (!status.thermalHeadroom.isNaN()) put("thermal_headroom", status.thermalHeadroom)
        put("drain_pct_per_h", status.drainPercentPerHour)
        put("cap", status.cap.name.removePrefix("CAP_").lowercase())
        put("effective_mode", status.effectiveRecordingMode.name)
        put("battery_pause_pct", batteryPausePct)
        put("charge_counter_uah", chargeCounterUah)
    }

    /** One line per axis that changed level, with the reading that moved it. */
    fun healthState(
        axis: Axis,
        from: Level,
        to: Level,
        reading: HealthSample,
        state: HealthState,
        batteryPausePct: Int,
    ) = event("health_state") {
            put("axis", axis.name.lowercase())
            put("from", from.name.lowercase())
            put("to", to.name.lowercase())
            put("battery_pct", reading.batteryPercent)
            put("battery_temp_c", reading.batteryTempC)
            put("charging", reading.plugged)
            put("thermal_status", reading.thermalStatus?.name?.lowercase() ?: "unknown")
            put("drain_pct_per_h", state.drainPercentPerHour)
            put("free_bytes", reading.freeBytes)
            put("floor_bytes", reading.floorBytes)
            put("floor_held", reading.floorHeld)
            put("battery_pause_pct", batteryPausePct)
            put("charge_counter_uah", reading.chargeCounterUah)
        }

    fun tailnet(present: Boolean) = event("tailnet") {
        put("present", present)
    }

    fun recordingReverted(from: RecordingMode, to: RecordingMode, dueAtMs: Long) = event("recording_revert") {
        put("from", from.name)
        put("to", to.name)
        put("due_at_ms", dueAtMs)
        put("late_ms", System.currentTimeMillis() - dueAtMs)
    }

    fun recordingCap(
        state: HealthState,
        requested: RecordingMode,
        effective: RecordingMode,
        batteryTempC: Float,
    ) = event("recording_cap") {
            put("cap", state.cap.name.lowercase())
            put("reason", state.capReason?.name?.lowercase() ?: "none")
            put("requested_mode", requested.name)
            put("effective_mode", effective.name)
            put("battery_temp_c", batteryTempC.toDouble())
        }

    fun soundEvent(category: String, levelDb: Float) = event("sound_event") {
        put("category", category)
        put("level_db", levelDb)
    }

    fun siren(on: Boolean, seconds: Int) = event("siren") {
        put("on", on)
        put("seconds", seconds)
    }

    fun alert(
        kind: String,
        recipients: Int,
        delivered: Int,
        healthLabel: String? = null,
        failureStatus: Int? = null,
        urgent: Boolean = false,
        held: Int = 0,
        remaining: Int? = null,
    ) = event("alert") {
        put("kind", kind)
        put("recipients", recipients)
        put("delivered", delivered)
        if (failureStatus != null) put("status", failureStatus)
        if (urgent) put("urgent", true)
        if (held > 0) put("held", held)
        if (remaining != null) put("remaining", remaining)
        if (kind == "health" && !healthLabel.isNullOrEmpty()) {
            put("label", healthLabel.removePrefix(HealthAlertLabels.PREFIX))
        }
    }

    fun throttle(step: String, engaged: Boolean, batteryTempC: Float, thermalStatus: ThermalStatus?) {
        log.append(DiagnosticsLines.throttle(
            ts = System.currentTimeMillis(),
            run = run,
            step = step,
            engaged = engaged,
            batteryTempC = batteryTempC.toDouble(),
            thermalStatus = thermalStatus?.name?.lowercase() ?: "unknown",
        ))
    }

    fun powerSaving(engaged: Boolean, reason: String) {
        log.append(DiagnosticsLines.powerSaving(System.currentTimeMillis(), run, engaged, reason))
    }

    fun audioListen(feed: String, started: Boolean, reason: String) {
        log.append(DiagnosticsLines.audioListen(System.currentTimeMillis(), run, feed, started, reason))
    }

    /**
     * The peer address is classified and dropped. The line says lan, tailnet or other.
     * A refused line over the per-key budget is counted instead of written.
     */
    fun tls(protocol: String, peerAddress: String?, accepted: Boolean, reason: String?) {
        val now = System.currentTimeMillis()
        val peer = PeerPath.classify(peerAddress)
        val suppressed = if (accepted) {
            null
        } else {
            when (val decision = refusalLog.onRefusal(peer, reason, now)) {
                RefusalLogLimiter.Decision.Drop -> return
                is RefusalLogLimiter.Decision.Record -> decision.suppressed.takeIf { it > 0 }
            }
        }
        log.append(DiagnosticsLines.tls(
            ts = now,
            run = run,
            protocol = protocol,
            peer = peer,
            accepted = accepted,
            reason = reason,
            suppressed = suppressed,
        ))
    }

    /** The peer address is classified and dropped. The line says lan, tailnet or other. */
    fun recordingTimerSet(mode: RecordingMode, revertTo: RecordingMode, dueAtMs: Long, peerAddress: String?) {
        log.append(DiagnosticsLines.recordingTimerSet(
            ts = System.currentTimeMillis(),
            run = run,
            mode = mode.name,
            revertTo = revertTo.name,
            dueAtMs = dueAtMs,
            via = PeerPath.classify(peerAddress),
        ))
    }

    /** One line per person episode that ended without spanning a second. */
    fun detectionDiscounted(label: String, sightings: Int, spanMs: Long) {
        log.append(DiagnosticsLines.detectionDiscounted(
            ts = System.currentTimeMillis(),
            run = run,
            label = label,
            sightings = sightings,
            spanMs = spanMs,
        ))
    }

    /** [durationMs] is how long the light was on. It is recorded on the off only. */
    fun spotlight(on: Boolean, auto: Boolean, luma: Float, durationMs: Long?) {
        log.append(DiagnosticsLines.spotlight(
            ts = System.currentTimeMillis(),
            run = run,
            on = on,
            auto = auto,
            luma = luma.toDouble(),
            durationMs = if (on) null else durationMs,
        ))
    }

    fun error(where: String, message: String?) = event("error") {
        put("where", where)
        put("message", message ?: "")
    }

    /** [errorCode] is the last CameraX camera-state error, when the camera has reported one. */
    fun cameraBlind(errorCode: Int?, errorName: String?) = event("camera_blind") {
        if (errorCode != null) put("camera_error", errorCode)
        if (errorName != null) put("camera_error_name", errorName)
    }

    fun cameraRecovered() = event("camera_recovered") {}

    /** The measured answer to which lenses can run at once; the fields are the probe's own. */
    fun lensProbe(result: JSONObject) = event("lens_probe") {
        result.keys().forEach { put(it, result.get(it)) }
    }

    /** [state] is "on" or "off". [reason] is "selection", "health", or "bind_failed". */
    fun rotation(auto: Boolean, degrees: Int, source: String) = event("rotation") {
        put("auto", auto)
        put("degrees", degrees)
        put("source", source)
    }

    /** [state] is "on" or "off". [source] is "viewer" or "local". */
    fun privacyMode(on: Boolean, source: String) = event("privacy_mode") {
        put("state", if (on) "on" else "off")
        put("source", source)
    }

    fun lensSwitch(from: String, to: String, captureRunning: Boolean) = event("lens_switch") {
        put("from", from)
        put("to", to)
        put("capture_running", captureRunning)
    }

    fun liveStart(sessionId: String, lenses: List<String>) = event("live") {
        put("state", "start")
        put("session", sessionId)
        put("lenses", lenses.joinToString(","))
    }

    fun liveStats(sessionId: String, stats: com.homecam.app.media.CameraMediaSession.Stats) = event("live_stats") {
        put("session", sessionId)
        put("fps", stats.framesPerSecond)
        put("frames_encoded", stats.framesEncoded)
        put("kbps", stats.bitrateKbps)
        put("limitation", stats.qualityLimitation)
        put("rtt_ms", stats.rttMs)
        put("packets_lost", stats.packetsLost)
        put("width", stats.width)
        put("height", stats.height)
    }

    fun liveEnd(sessionId: String, reason: String, detail: String, durationMs: Long) = event("live") {
        put("state", "end")
        put("session", sessionId)
        put("reason", reason)
        put("detail", detail)
        put("duration_ms", durationMs)
    }

    fun secondaryLens(state: String, reason: String) = event("secondary_lens") {
        put("state", state)
        put("reason", reason)
    }

    private inline fun event(type: String, build: JSONObject.() -> Unit) {
        val line = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("run", run)
            .put("event", type)
            .apply(build)
            .toString()
        log.append(line)
    }

    /** The previous run ended in a kill if the last line written was anything but a clean stop. */
    /** Work still winding down can log after the stop, so the stop need not be the last line of its run. */
    private fun lastRunWasKilled(): Boolean = runCatching {
        if (!file.exists()) return false
        file.useLines { lines ->
            val last = lines.filter { "service_st" in it }
                .map { JSONObject(it).optString("event") }
                .lastOrNull { it == "service_start" || it == "service_stop" }
            last == "service_start"
        }
    }.getOrDefault(false)

    private companion object {
        const val TAG = "CameraDiagnostics"
    }
}
