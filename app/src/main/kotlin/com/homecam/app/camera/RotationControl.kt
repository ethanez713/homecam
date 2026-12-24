package com.homecam.app.camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.OrientationEventListener
import com.homecam.core.media.AutoRotation
import com.homecam.proto.Rotation

/** A lens whose picture can be turned. */
interface TurnableLens {
    val front: Boolean
    val orientationDegrees: Int
    fun setOrientation(degrees: Int)
}

/** Which way up the phone is, and a way to ask to be woken once it has been held there. */
interface AngleSensor {
    /** [onAngle] gets degrees, or a negative number when the phone lies flat. */
    fun start(onAngle: (Int) -> Unit)
    fun stop()

    /** Replaces any wake-up still waiting. */
    fun wakeIn(delayMs: Long, action: () -> Unit)
    fun cancelWake()
}

/**
 * Keeps the picture upright: to the quarter turn the owner set, or to the way the phone is held
 * when rotation is automatic. The settings and the sensor arrive on different threads.
 */
class RotationControl(
    private val setting: () -> Rotation,
    /** Every open lens, primary first. Empty until the first one opens. */
    private val lenses: () -> List<TurnableLens>,
    private val sensor: AngleSensor,
    private val log: (auto: Boolean, degrees: Int, source: String) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val hysteresis = AutoRotation.Hysteresis()
    private var auto = false
    private var deviceQuarter: Int? = null
    private var heldAngle = AutoRotation.UNKNOWN

    /** The quarter a viewer just set by hand, so the settings write that follows is logged as theirs. */
    private var manualEcho: Int? = null
    private var logged: Triple<Boolean, Int, String>? = null

    fun setByHand(degrees: Int) {
        val quarter = AutoRotation.quarter(degrees)
        synchronized(lock) {
            auto = false
            manualEcho = quarter
            applyManual(quarter, MANUAL)
        }
        stop()
    }

    fun onSetting(rotation: Rotation) {
        val listen = synchronized(lock) {
            if (rotation.auto) {
                manualEcho = null
                auto = true
                val quarter = deviceQuarter
                if (quarter != null) applyDeviceQuarter(quarter, SETTING) else note(true, SETTING)
                true
            } else {
                auto = false
                val quarter = AutoRotation.quarter(rotation.degrees)
                val source = if (manualEcho == quarter) MANUAL else SETTING
                manualEcho = null
                applyManual(quarter, source)
                false
            }
        }
        if (listen) sensor.start(::onAngle) else stop()
    }

    fun stop() {
        sensor.stop()
        sensor.cancelWake()
    }

    /** What a lens that is about to open should be turned by. */
    fun degreesFor(front: Boolean): Int = synchronized(lock) {
        val rotation = setting()
        val quarter = deviceQuarter
        when {
            rotation.auto && quarter != null -> AutoRotation.extraDegrees(quarter, front)
            rotation.auto -> 0
            else -> AutoRotation.quarter(rotation.degrees)
        }
    }

    /** The primary now films through another lens; the front one uses the opposite quarter of the same device turn. */
    fun onPrimaryLensChanged() {
        val primary = lenses().firstOrNull() ?: return
        primary.setOrientation(degreesFor(primary.front))
        synchronized(lock) {
            val auto = setting().auto
            note(auto, if (auto && deviceQuarter != null) SENSOR else SETTING)
        }
    }

    private fun onAngle(orientation: Int) {
        val known = orientation >= 0
        val wake = synchronized(lock) {
            if (!auto) return@synchronized false
            heldAngle = if (known) orientation else AutoRotation.UNKNOWN
            publish(hysteresis.update(heldAngle, nowMs()))
            known
        }
        sensor.cancelWake()
        if (wake) sensor.wakeIn(AutoRotation.HOLD_MS, ::confirmHeldAngle)
    }

    /** The sensor says nothing while the phone is still, which is just when a new quarter becomes settled. */
    private fun confirmHeldAngle() {
        val again = synchronized(lock) {
            if (!auto || heldAngle < 0) return@synchronized false
            publish(hysteresis.update(heldAngle, nowMs()))
            hysteresis.pending
        }
        if (again) sensor.wakeIn(AutoRotation.HOLD_MS, ::confirmHeldAngle)
    }

    private fun publish(quarter: Int?) {
        if (quarter == null || quarter == deviceQuarter) return
        deviceQuarter = quarter
        applyDeviceQuarter(quarter, SENSOR)
    }

    private fun applyManual(quarter: Int, source: String) {
        lenses().forEach { it.setOrientation(quarter) }
        note(false, source)
    }

    private fun applyDeviceQuarter(quarter: Int, source: String) {
        lenses().forEach { it.setOrientation(AutoRotation.extraDegrees(quarter, it.front)) }
        note(true, source)
    }

    private fun note(auto: Boolean, source: String) {
        val degrees = lenses().firstOrNull()?.orientationDegrees ?: return
        val next = Triple(auto, degrees, source)
        if (next == logged) return
        logged = next
        log(auto, degrees, source)
    }

    private companion object {
        const val MANUAL = "manual"
        const val SETTING = "setting"
        const val SENSOR = "sensor"
    }
}

class PhoneAngleSensor(private val context: Context) : AngleSensor {

    private val handler = Handler(Looper.getMainLooper())
    private var listener: OrientationEventListener? = null
    private var onAngle: (Int) -> Unit = {}
    private var onWake: () -> Unit = {}
    private val wake = Runnable { onWake() }

    override fun start(onAngle: (Int) -> Unit) {
        this.onAngle = onAngle
        val listener = listener ?: object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) = this@PhoneAngleSensor.onAngle(orientation)
        }.also { listener = it }
        if (listener.canDetectOrientation()) listener.enable()
    }

    override fun stop() {
        listener?.disable()
    }

    override fun wakeIn(delayMs: Long, action: () -> Unit) {
        cancelWake()
        onWake = action
        handler.postDelayed(wake, delayMs)
    }

    override fun cancelWake() = handler.removeCallbacks(wake)
}
