package com.homecam.core.rpc

import com.homecam.proto.Capabilities

/**
 * Turns a camera's advertised [Capabilities] into which optional viewer controls should be
 * offered. The dispatcher already makes an unsupported control a harmless no-op; this is
 * what stops the UI from *offering* it — a torch button on a phone with no flash is a
 * button that lies about what pressing it will do.
 *
 * Only optional, hardware- or feature-dependent controls appear here. Things every camera
 * can always do — arm, alias, zoom, view clips — are not gated and are not listed.
 */
object ControlGating {

    data class Gates(
        val torch: Boolean,
        val pushToTalk: Boolean,
        val lensSwitch: Boolean,
        val siren: Boolean,
        val spotlight: Boolean,
        val soundDetection: Boolean,
        val hardwareProtection: Boolean,
    )

    fun gatesFor(capabilities: Capabilities): Gates = Gates(
        torch = capabilities.torch,
        pushToTalk = capabilities.audioOut,
        lensSwitch = capabilities.multiLens,
        siren = capabilities.siren,
        spotlight = capabilities.spotlight,
        soundDetection = capabilities.soundDetection,
        hardwareProtection = capabilities.hardwareProtection,
    )
}
