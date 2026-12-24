package com.homecam.app.camera

import androidx.lifecycle.LifecycleService
import com.homecam.app.AppGraph
import com.homecam.app.data.ClipStore
import com.homecam.app.detect.DetectionPipeline
import com.homecam.app.detect.SharedObjectDetector
import com.homecam.app.media.CameraBinder
import com.homecam.app.media.CameraMediaSession
import com.homecam.app.media.CameraMediaSession.LensVideo
import com.homecam.app.media.ClipRecorder
import com.homecam.app.media.ContinuousCapture
import com.homecam.app.media.ContinuousCapture.Format
import com.homecam.core.health.Cap
import com.homecam.core.lens.LensEntry
import com.homecam.core.lens.LensRegions
import com.homecam.core.lens.LensSelections
import com.homecam.core.media.CaptureQuality
import com.homecam.proto.LensPair
import com.homecam.proto.QualityTier

/**
 * The lenses this camera has open: the primary, which stays open for as long as the service runs
 * and changes which lens it films through, and at most one other beside it.
 */
class LensPipelines(
    private val service: LifecycleService,
    private val graph: AppGraph,
    private val clips: ClipStore,
    private val rotation: RotationControl,
    private val zoomLock: ZoomLock,
    private val spotlight: Spotlight,
    private val host: Host,
) {
    interface Host {
        val privacyOn: Boolean
        val healthAllowsSecond: Boolean
        val recordingCap: Cap
        val powerSaving: Boolean
        val liveMedia: CameraMediaSession?

        /** True when something else is holding the capture size down and will apply [next] when it lets go. */
        fun holdsFormat(next: Format): Boolean
        fun publishSecondPaused(paused: Boolean)
        fun onMotion()
        fun onDetection(
            from: LensPipeline,
            detections: List<DetectionPipeline.LabelledDetection>,
            thumbnailJpeg: ByteArray?,
            atMs: Long,
        )
        fun onManualResult(written: ClipRecorder.Written)
    }

    private val second = SecondLens(SecondLensHost())
    private val binder = CameraBinder(service, service).also { it.onConcurrentBindFailed = second::onBindFailed }
    private val detector = SharedObjectDetector(service)

    /** Privacy mode and a capture restart both stop and start captures, from different threads. */
    private val lock = Any()
    private var captureThrottled = false
    private var detectorThrottled = false

    lateinit var primary: LensPipeline
        private set
    @Volatile var secondary: LensPipeline? = null
        private set

    /** Primary first. Empty until [openPrimary]. */
    val all: List<LensPipeline> get() = listOfNotNull(if (::primary.isInitialized) primary else null, secondary)
    val captures: List<ContinuousCapture> get() = all.map { it.capture }
    val recorders: List<Recorder> get() = all.map { it.recorder }

    /** The selected second lens as a live session wants it: without a capture while it is paused. */
    val secondaryVideo: LensVideo?
        get() = selectedSecondary()?.let { selected ->
            LensVideo(selected.id, secondary?.takeIf { it.lensId == selected.id }?.capture)
        }

    /** Privacy mode opens the pipeline without the camera. */
    fun openPrimary(startCapture: Boolean) {
        val id = LensSelections.primaryOf(graph.settings.current)
        val quality = CaptureQuality.profile(
            CaptureQuality.clamp(graph.settings.current.qualityTier, CapabilityProvider.resolutions(service)),
        )
        primary = open(id, LensSource.lens(service, id), formatOf(quality), quality.bitrateBps, first = true, startCapture)
        primary.recorder.onManualResult = host::onManualResult
    }

    /** Films the primary through [id]; its pipeline, and everything listening to it, stays. */
    fun selectPrimary(id: String) {
        if (primary.lensId != id) {
            graph.diagnostics.lensSwitch(primary.lensId, id, primary.capture.running)
            zoomLock.onLeaving(primary.capture, primary.lensId)
        }
        host.liveMedia?.onPrimaryLens(id)
        primary.lensId = id
        primary.recorder.lensId = id
        val entry = LensSource.lens(service, id) ?: return
        primary.lens = entry
        zoomLock.applyTo(primary.capture, id)
        primary.capture.setLens(entry) { LensRegions.maskFor(graph.settings.current, id) }
        rotation.onPrimaryLensChanged()
    }

    fun reconcileSecond(reason: String) = second.reconcile(reason)

    fun applyQuality(tier: QualityTier) {
        val quality = CaptureQuality.profile(tier)
        val format = formatOf(quality)
        if (primary.capture.format != format && !host.holdsFormat(format)) primary.capture.setFormat(format)
        primary.recorder.applyConfig(configOf(format, quality.bitrateBps))
        secondary?.let { it.recorder.applyConfig(configOf(fit(it), quality.bitrateBps)) }
    }

    fun setCaptureThrottled(on: Boolean) {
        captureThrottled = on
        captures.forEach { it.setThermalThrottle(on) }
    }

    fun setDetectorThrottled(on: Boolean) {
        detectorThrottled = on
        all.forEach { it.detection.setThrottled(on) }
    }

    /** The mask processor, and every sink on it, survives this; only the capturer is new. */
    fun restart() {
        synchronized(lock) {
            if (host.privacyOn) return
            all.forEach {
                it.capture.stop()
                start(it)
            }
        }
    }

    fun enterPrivacy() {
        synchronized(lock) {
            all.forEach {
                it.recorder.setSuppressed(true)
                it.capture.removeSink(it.detection)
                it.capture.stop()
            }
        }
    }

    fun leavePrivacy() {
        synchronized(lock) {
            if (host.privacyOn) return
            reopen(primary)
            secondary?.takeIf { !second.bindFailed && host.healthAllowsSecond }?.let(::reopen)
        }
    }

    fun close() {
        stopSecondary()
        if (::primary.isInitialized) primary.stop()
    }

    private fun reopen(pipeline: LensPipeline) {
        val settings = graph.settings.current
        pipeline.setOrientation(rotation.degreesFor(pipeline.front))
        if (!pipeline.capture.running) start(pipeline)
        pipeline.capture.addSink(pipeline.detection)
        pipeline.recorder.setArmed(settings.armed)
        pipeline.recorder.setMode(settings.recordingMode)
        pipeline.recorder.setCap(host.recordingCap)
        pipeline.recorder.setSuppressed(false)
    }

    private fun start(pipeline: LensPipeline) = pipeline.capture.start(
        mask = LensRegions.maskFor(graph.settings.current, pipeline.lensId),
        lens = pipeline.lens,
    )

    /** A stored secondary that the proven pairs no longer cover is not selected. */
    private fun selectedSecondary(): LensEntry? {
        val selection = graph.settings.current.lens
        if (selection.secondaryCount == 0) return null
        val advertised = LensSource.lenses(service).map { it.id }
        if (LensSelections.rejection(selection, advertised, ConcurrentPairs.read(service)) != null) return null
        return LensSource.lens(service, selection.getSecondary(0))
    }

    private fun startSecondary(id: String) {
        val entry = LensSource.lens(service, id) ?: return
        if (host.privacyOn) return
        synchronized(lock) {
            if (host.privacyOn) return
            val bitrate = CaptureQuality.profile(
                CaptureQuality.clamp(graph.settings.current.qualityTier, CapabilityProvider.resolutions(service)),
            ).bitrateBps
            val opened = open(id, entry, sizeBesidePrimary(id), bitrate, first = false, startCapture = true)
            if (host.privacyOn) {
                opened.stop()
                return
            }
            secondary = opened
            host.liveMedia?.onCaptureRunning(id, opened.capture)
        }
    }

    private fun stopSecondary() {
        val stopping = secondary ?: return
        host.liveMedia?.onCaptureStopped(stopping.lensId)
        spotlight.onLensStopping(stopping)
        stopping.stop()
        secondary = null
    }

    private fun sizeBesidePrimary(secondaryId: String) =
        fitPair(primary.capture.format, primary.lensId, secondaryId, ConcurrentPairs.read(service))

    private fun fit(second: LensPipeline): Format = sizeBesidePrimary(second.lensId).also {
        if (second.capture.format != it) second.capture.setFormat(it)
    }

    private fun open(
        lensId: String,
        lens: LensEntry?,
        format: Format,
        bitrate: Int,
        first: Boolean,
        startCapture: Boolean,
    ): LensPipeline {
        val settings = graph.settings.current
        val capture = ContinuousCapture(service, service, binder, bindFirst = first)
        capture.setOrientation(rotation.degreesFor(lens?.front == true))
        capture.setOsd(settings.osd, settings.alias)
        zoomLock.applyTo(capture, lensId)
        if (first) {
            capture.setLowLight(settings.lowLight)
        } else {
            capture.setPowerSaving(host.powerSaving)
            capture.setThermalThrottle(captureThrottled)
        }
        if (startCapture) {
            capture.start(format = format, mask = LensRegions.maskFor(graph.settings.current, lensId), lens = lens)
        } else {
            capture.setFormat(format)
        }
        val recorder = Recorder(graph, capture, clips, lensId, config = configOf(format, bitrate)).also {
            if (startCapture) it.start() else it.setSuppressed(true)
            it.setArmed(graph.settings.current.armed)
            it.setMode(graph.settings.current.recordingMode)
            if (!first) it.setCap(host.recordingCap)
        }
        var pipeline: LensPipeline? = null
        val detection = DetectionPipeline(
            context = service,
            settings = { graph.settings.current },
            lensId = { pipeline?.lensId ?: lensId },
            onMotion = host::onMotion,
            detect = detector.attach(),
            onReplay = { detections, atMs -> pipeline?.recorder?.onDetection(detections, atMs) },
            onDiscounted = graph.diagnostics::detectionDiscounted,
            onEvent = { detections, thumbnailJpeg, atMs ->
                pipeline?.let { host.onDetection(it, detections, thumbnailJpeg, atMs) }
            },
        )
        if (!first && detectorThrottled) detection.setThrottled(true)
        capture.addSink(detection)
        return LensPipeline(lensId, capture, recorder, detection, lens, detector::detach).also { pipeline = it }
    }

    private inner class SecondLensHost : SecondLens.Host {
        override val privacyOn get() = host.privacyOn
        override val healthAllows get() = host.healthAllowsSecond
        override fun selected() = selectedSecondary()?.id
        override fun running() = secondary?.lensId
        override fun start(lensId: String) = startSecondary(lensId)
        override fun stop() = stopSecondary()
        override fun fit() { secondary?.let(::fit) }
        override fun publishPaused(paused: Boolean) = host.publishSecondPaused(paused)
        override fun log(on: Boolean, reason: String) = graph.diagnostics.secondaryLens(if (on) "on" else "off", reason)
        override fun logBindFailure(message: String?) = graph.diagnostics.error("concurrent_bind", message)
    }

    companion object {
        private fun formatOf(quality: CaptureQuality.Profile) = Format(quality.width, quality.height, quality.fps)

        private fun configOf(format: Format, bitrate: Int) =
            ClipRecorder.Config(width = format.width, height = format.height, framerate = format.framerate, bitrate = bitrate)

        /**
         * The proven pair names the largest size both lenses held. The second lens also stays at or
         * below whatever the primary is running.
         */
        fun fitPair(primary: Format, primaryId: String, secondaryId: String, pairs: List<LensPair>): Format {
            val max = pairs.firstOrNull { LensSelections.paired(primaryId, secondaryId, listOf(it)) }?.max ?: return primary
            if (max.width <= 0 || max.height <= 0) return primary
            return primary.copy(width = minOf(primary.width, max.width), height = minOf(primary.height, max.height))
        }
    }
}
