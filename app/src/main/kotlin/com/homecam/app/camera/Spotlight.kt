package com.homecam.app.camera

import com.homecam.core.response.ResponsePolicy

/** An open lens and the torch beside it. */
interface LitLens {
    /** Null when this lens has no catalog entry to say. */
    val hasFlash: Boolean?
    val torchOn: Boolean
    val averageLuma: Float
    fun setTorch(on: Boolean)
}

/**
 * The torch used deliberately as a light: by a viewer, or by the camera itself for a while after it
 * sees something in the dark.
 */
class Spotlight(
    /** Every open lens, primary first. */
    private val lenses: () -> List<LitLens>,
    private val autoEnabled: () -> Boolean,
    private val phoneHasFlash: () -> Boolean,
    /** Writes the audit row. [by] is null when the camera did it. */
    private val record: (detail: String, by: Actor?) -> Unit,
    private val log: (on: Boolean, auto: Boolean, luma: Float, durationMs: Long?) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var autoOn = false
    @Volatile private var autoOffAtMs = 0L
    @Volatile private var lit: LitLens? = null
    private var loggedOn = false
    private var loggedAuto = false
    private var onSinceMs = 0L

    /** The live view's own torch button, which is not a response action and is not audited. */
    fun setTorch(on: Boolean) {
        autoOn = false
        lenses().first().setTorch(on)
    }

    fun set(on: Boolean, by: Actor?) {
        val primary = lenses().first()
        lit?.takeIf { it !== primary }?.setTorch(false)
        primary.setTorch(on)
        val wasAuto = autoOn
        autoOn = false
        if (on) lit = primary
        record(if (on) "spotlight on" else "spotlight off", by)
        note(on = on, auto = if (on) false else wasAuto)
        if (!on) lit = null
    }

    /** Lights the scene when the lens beside the torch is the one that saw something, and keeps it lit while it does. */
    fun onDetection(from: LitLens) {
        val flash = flashLens() ?: return
        if (from !== flash) return
        val dark = flash.averageLuma < ResponsePolicy.DARK_LUMA_THRESHOLD
        if (!ResponsePolicy.autoSpotlightEngages(autoEnabled(), hasFlash = true, isDark = dark)) return
        if (!autoOn) {
            // Already lit by a person, who gets to say when it goes off.
            if (flash.torchOn) return
            flash.setTorch(true)
            lit = flash
            autoOn = true
            record("spotlight (auto)", null)
            note(on = true, auto = true)
        }
        autoOffAtMs = nowMs() + AUTO_MS
    }

    fun tick() {
        if (autoOn && nowMs() > autoOffAtMs) endAuto(lit ?: lenses().first())
    }

    /** Called before [lens] closes. */
    fun onLensStopping(lens: LitLens) {
        if (autoOn && lit === lens) endAuto(lens)
    }

    private fun endAuto(lens: LitLens) {
        lens.setTorch(false)
        autoOn = false
        note(on = false, auto = true)
        lit = null
    }

    /** A single lens with no catalog entry goes by whether the phone has a flash at all. */
    private fun flashLens(): LitLens? {
        val open = lenses()
        return open.firstOrNull { it.hasFlash == true }
            ?: open.singleOrNull()?.takeIf { it.hasFlash == null && phoneHasFlash() }
    }

    /** Logs only when the light, or whether it is the automatic one, changes. */
    private fun note(on: Boolean, auto: Boolean) {
        if (on == loggedOn && auto == loggedAuto) return
        val durationMs = if (!on && onSinceMs != 0L) nowMs() - onSinceMs else null
        if (on && !loggedOn) onSinceMs = nowMs()
        if (!on) onSinceMs = 0L
        loggedOn = on
        loggedAuto = auto
        val metered = lit.takeIf { auto } ?: lenses().firstOrNull()
        log(on, auto, metered?.averageLuma ?: 0f, durationMs)
    }

    companion object {
        const val AUTO_MS = 20_000L
    }
}
