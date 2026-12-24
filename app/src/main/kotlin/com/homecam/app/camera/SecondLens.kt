package com.homecam.app.camera

/**
 * Whether the second lens runs. It needs to be selected, allowed by the phone's health, and not
 * already refused by the camera hardware; privacy mode leaves it as it is, apart from a lens that is
 * not the selected one any more.
 */
class SecondLens(private val host: Host) {

    interface Host {
        val privacyOn: Boolean
        val healthAllows: Boolean

        /** The selected second lens, if the phone has proven that it can run beside the primary. */
        fun selected(): String?
        fun running(): String?

        /** Privacy mode that arrives meanwhile leaves it stopped. */
        fun start(lensId: String)
        fun stop()

        /** Keeps the running lens within the size the pair has proven and the primary is using. */
        fun fit()

        /** A second lens is selected and not running. */
        fun publishPaused(paused: Boolean)
        fun log(on: Boolean, reason: String)
        fun logBindFailure(message: String?)
    }

    /** The HAL refused this pair. Health must not start it again until the selection changes. */
    var bindFailed = false
        private set
    private var announced: Boolean? = null

    fun reconcile(reason: String) {
        if (reason == SELECTION) bindFailed = false
        val selected = host.selected()
        val running = host.running()
        when {
            host.privacyOn -> if (running != null && running != selected) stop(SELECTION)
            bindFailed -> Unit
            selected != null && host.healthAllows ->
                if (running == selected) {
                    host.fit()
                } else {
                    if (running != null) stop(SELECTION)
                    host.start(selected)
                    announce(on = true, reason = reason)
                }
            running != null -> stop(if (selected == null) SELECTION else HEALTH)
            selected != null -> announce(on = false, reason = HEALTH)
        }
        host.publishPaused(selected != null && host.running() == null)
    }

    fun onBindFailed(error: Exception) {
        bindFailed = true
        host.stop()
        host.publishPaused(true)
        host.log(on = false, reason = "bind_failed")
        announced = false
        host.logBindFailure(error.message)
    }

    private fun stop(reason: String) {
        host.stop()
        announce(on = false, reason = reason)
    }

    private fun announce(on: Boolean, reason: String) {
        if (announced == on) return
        announced = on
        host.log(on, reason)
    }

    companion object {
        const val SELECTION = "selection"
        const val HEALTH = "health"
        const val PRIVACY = "privacy"
    }
}
