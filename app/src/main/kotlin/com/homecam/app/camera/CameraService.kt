package com.homecam.app.camera

import androidx.lifecycle.LifecycleService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.homecam.app.AppGraph
import com.homecam.app.BootReceiver
import com.homecam.app.net.MdnsAdvertiser
import com.homecam.app.net.Signaling
import com.homecam.app.net.SignalingServer
import com.homecam.app.alerts.Alerts
import com.homecam.app.data.ClipStore
import com.homecam.app.data.unlockedSinceBoot
import com.homecam.app.detect.AudioDetectionPipeline
import com.homecam.app.detect.DetectionPipeline
import com.homecam.app.media.CameraXVideoCapturer
import com.homecam.app.media.ClipRecorder
import com.homecam.app.media.ContinuousCapture
import com.homecam.app.media.WebRtc
import com.homecam.core.diagnostics.PowerSavingReason
import com.homecam.core.media.CaptureQuality
import com.homecam.core.health.Axis
import com.homecam.core.lens.LensSelections
import com.homecam.core.media.PowerSaving
import com.homecam.core.health.HealthProtocol
import com.homecam.core.health.HealthSample
import com.homecam.core.health.HealthState
import com.homecam.core.health.TailnetAlert
import com.homecam.core.health.RecordingTimer
import com.homecam.core.rpc.Controls
import com.homecam.core.rpc.RpcException
import com.homecam.proto.AuditEvent
import com.homecam.proto.RpcError
import com.homecam.proto.Bye
import com.homecam.proto.Candidate
import com.homecam.proto.Sdp
import com.homecam.proto.SessionConfig
import com.homecam.proto.PrivacyMask
import com.homecam.proto.RpcMessage
import com.homecam.proto.SessionStatus
import com.homecam.proto.ZoomInLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the camera alive across days: the signaling server, the mDNS advertisement and
 * the capture pipeline all hang off this. It is a foreground service of type
 * `camera` rather than `dataSync` because `dataSync` is capped at a few hours a day from
 * Android 15, which would quietly kill a camera that is supposed to run for weeks.
 */
class CameraService : LifecycleService(), MediaController, SignalingServer.Listener {

    private lateinit var graph: AppGraph
    private lateinit var node: CameraNode
    @Volatile private var server: SignalingServer? = null
    private var mdns: MdnsAdvertiser? = null
    private lateinit var notifications: CameraNotifications
    private lateinit var rotation: RotationControl
    private lateinit var zoomLock: ZoomLock
    private val recovery by lazy { CaptureRecovery(RecoveryHost(), lifecycleScope, SystemClock::elapsedRealtime) }
    private lateinit var live: LiveView
    private lateinit var spotlight: Spotlight
    private lateinit var responses: ResponseActions
    private lateinit var clips: ClipStore
    private lateinit var lenses: LensPipelines
    private lateinit var powerSaving: PowerSaving
    private lateinit var hardware: HardwareMonitor
    private lateinit var tailnet: TailnetMonitor
    private lateinit var audioDetection: AudioDetectionPipeline
    private val screen = ScreenDimmer().also { ScreenDimmer.attach(it) }
    private lateinit var throttle: ThermalThrottle
    private lateinit var alerts: Alerts
    private val siren by lazy { Siren(graph.state) }
    @Volatile private var secondaryPaused = false
    /** What onCreate already applied, so the first settings replay is not a second change. */
    private var privacyApplied = false

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph.get(this)
        val sirenInterrupted = Siren.recoverInterrupted(graph.state)
        node = graph.cameraNode
        privacyApplied = graph.settings.current.privacyMode
        rotation = RotationControl(
            setting = { graph.settings.current.rotation },
            lenses = { lenses.all },
            sensor = PhoneAngleSensor(this),
            log = graph.diagnostics::rotation,
        )
        graph.diagnostics.start(startReason, sirenInterrupted, beforeUnlock = !unlockedSinceBoot())
        startReason = "restart"
        notifications = CameraNotifications(this, { graph.settings.current.alias }, ::privacyOn)
        notifications.createChannels()
        BootReceiver.clearWarning(this)
        // Android refuses this when it restarts the service with nothing on screen. The
        // camera gives no frames then either, and tapping the notification mends both.
        runCatching { notifications.enterForeground(viewerLabel = null) }.onFailure {
            Log.w(TAG, "could not enter the foreground", it)
            graph.diagnostics.error("foreground", it.message)
            notifications.showPaused()
        }

        clips = ClipStore.ofCamera(graph)
        live = LiveView(this, graph, LiveHost(), lifecycleScope)
        spotlight = Spotlight(
            lenses = { lenses.all },
            autoEnabled = { graph.settings.current.autoSpotlight },
            phoneHasFlash = { packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH) },
            record = ::recordResponseAction,
            log = graph.diagnostics::spotlight,
        )
        responses = ResponseActions(
            settings = { graph.settings.current },
            soundSiren = { siren.start(it) },
            stopSiren = { siren.stop() },
            refusePrivate = ::refusePrivate,
            record = ::recordResponseAction,
            alert = { alerts.onResponseAction(it) },
            log = graph.diagnostics::siren,
            remind = { notifications.showDetectionReminder() },
        )
        zoomLock = ZoomLock(setting = { graph.settings.current.zoomInLock }, store = ::storeZoomLock)
        lenses = LensPipelines(this, graph, clips, rotation, zoomLock, spotlight, LensHost())
        lenses.openPrimary(startCapture = !privacyApplied)
        powerSaving = PowerSaving(
            setSaving = { saving ->
                lenses.captures.fold(false) { changed, each -> each.setPowerSaving(saving) || changed }
            },
            log = { engaged, reason -> graph.diagnostics.powerSaving(engaged, reason) },
        ).also { it.setEnabled(autoPowerSavingEnabled()) }
        throttle = ThermalThrottle(
            setCaptureThrottled = lenses::setCaptureThrottled,
            setDetectorThrottled = lenses::setDetectorThrottled,
            live = LiveSessionThrottle(
                session = { live.media },
                format = { lenses.primary.capture.format },
                applyFormat = { next ->
                    lenses.primary.capture.setFormat(next)
                    live.applyScale()
                },
            ),
            screen = screen,
        ).also { created ->
            created.listener = ThrottleStepListener { step, engaged, _, reading ->
                graph.diagnostics.throttle(step, engaged, reading.batteryTempC, reading.thermalStatus)
            }
        }
        hardware = HardwareMonitor(graph, clips, ::onHealthChange).also { it.start() }
        tailnet = TailnetMonitor(graph, ::onTailnet)
        startClipRollover()

        startServer()
        alerts = Alerts(graph)
        audioDetection = AudioDetectionPipeline(
            context = this,
            settings = { graph.settings.current },
            onEvent = { category, levelDb, push ->
                val now = System.currentTimeMillis()
                lenses.recorders.forEach { it.onSoundEvent(category, now) }
                if (push) alerts.onDetection(listOf(category), clipId = "", thumbnailJpeg = null)
                graph.diagnostics.soundEvent(category, levelDb)
            },
        ).also {
            it.onSound = { powerSaving.release(PowerSavingReason.SOUND) }
            it.onListen = { feed, started, reason -> graph.diagnostics.audioListen(feed, started, reason) }
            if (privacyApplied) it.setPrivacy(true) else it.sync()
        }
        WebRtc.capturedAudio = { audioDetection.onLiveSamples(it) }
        registerReceiver(firstUnlock, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        if (unlockedSinceBoot()) onUnlocked()
        observeArming()
        observeLens()
        observeRecordingMode()
        observeQuality()
        observeHardwareProtection()
        observeSoundSettings()
        observeRotation()
        observeOsd()
        observePrivacy()
        observeLowLight()
        observeZoomLock()
        observeAutoPowerSaving()
        mdns = MdnsAdvertiser(this).also { it.start(Signaling.DEFAULT_PORT) }
        runningInstance = this
        running.value = true
        watchFrames()
    }

    private val firstUnlock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onUnlocked()
        }
    }

    /** What ordinary app storage has to be readable for: the worker's own database, and sealed clips. */
    private fun onUnlocked() {
        runCatching { ClipPruneWorker.schedule(this) }.onFailure { graph.diagnostics.error("prune_schedule", it.message) }
        graph.scope.launch { clips.sealFinished()?.let(graph.diagnostics::clipsSealed) }
    }

    private fun startServer() {
        server = SignalingServer(graph, node).also {
            it.listener = this
            it.mediaController = this
            it.clipStore = clips
            it.statusProvider.hardware = hardware
            it.statusProvider.secondaryPaused = secondaryPaused
            it.onFailed = { cause -> replaceServer(it, cause) }
            it.start()
        }
    }

    /** A camera nobody can reach looks, from the hallway, exactly like one that works. */
    private fun replaceServer(failed: SignalingServer, cause: Exception) {
        graph.diagnostics.error("signaling", cause.toString())
        lifecycleScope.launch {
            kotlinx.coroutines.delay(SERVER_RETRY_MS)
            if (server === failed) startServer()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_RESUME_CAPTURE) {
            val done = whenResumed.also { whenResumed = null }
            if (recovery.isBlind) {
                recovery.resume(done ?: {})
            } else {
                // startForegroundService still obliges a startForeground call.
                notifications.enterForeground(liveViewer.value)
                done?.invoke()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (runningInstance === this) runningInstance = null
        unregisterReceiver(firstUnlock)
        rotation.stop()
        running.value = false
        blind.value = false
        // First, so a later teardown failure cannot skip putting the alarm volume back.
        siren.stop()
        if (::throttle.isInitialized) throttle.forceRelease()
        ScreenDimmer.detach(screen)
        notifications.cancelPaused()
        graph.diagnostics.stop("destroy")
        // Before the server stops, or the viewer only ever sees the socket drop.
        runBlocking {
            withTimeoutOrNull(SHUTDOWN_GRACE_MS.toLong()) { live.end(Bye.Reason.CAMERA_DISABLED, "camera stopped") }
        }
        mdns?.stop()
        hardware.stop()
        WebRtc.capturedAudio = null
        audioDetection.close()
        lenses.close()
        runCatching { server?.stop(SHUTDOWN_GRACE_MS) }
            .onFailure { Log.w(TAG, "signaling server did not stop cleanly", it) }
        graph.scope.launch { graph.audit.record(AuditEvent.Kind.CAMERA_STOPPED) }
        super.onDestroy()
    }

    /** §2.7: while a session is live the camera device itself says so, unmissably. */
    private fun showLive(viewerLabel: String?) {
        liveViewer.value = viewerLabel
        notifications.showStatus(viewerLabel)
    }

    /** Closes a clip once nothing has been detected for its tail duration. */
    private fun startClipRollover() {
        lifecycleScope.launch {
            var ticks = 0
            while (true) {
                kotlinx.coroutines.delay(ROLLOVER_TICK_MS)
                lenses.recorders.forEach { it.tick() }
                powerSaving.tick(sceneIdle = live.media == null && lenses.recorders.none { it.eventInProgress })
                statusFromPipeline()
                if (ticks % HARDWARE_SAMPLE_EVERY_TICKS == 0) {
                    sampleHardware()
                    sampleTailnet()
                }
                revertTimedRecording()
                spotlight.tick()
                responses.tick()
                // Blindness is fifteen seconds without a frame, so the rollover tick
                // already wakes often enough to notice it.
                watchFrames()
                if (ticks % HEARTBEAT_EVERY_TICKS == 0) {
                    emitHeartbeat()
                    pruneBeforeUnlock()
                }
                ticks++
            }
        }
    }

    /** The prune worker cannot run until the phone is unlocked. */
    private fun pruneBeforeUnlock() {
        if (unlockedSinceBoot()) return
        graph.scope.launch { graph.diagnostics.prune(clips.prune(graph.settings.current.retention)) }
    }

    /** A periodic health line so a soak failure can be correlated with the state at the time. */
    private fun emitHeartbeat() {
        graph.scope.launch {
            val clipBytes = graph.database.clips().all().sumOf { it.sizeBytes }
            graph.diagnostics.heartbeat(
                status = server?.statusProvider?.snapshot(clipBytes) ?: return@launch,
                recording = lenses.recorders.any { it.recording },
                mode = graph.settings.current.recordingMode.name,
                batteryPausePct = HealthProtocol.configOf(graph.settings.current).batteryPausePercent,
                chargeCounterUah = hardware.chargeCounterUah,
            )
        }
    }

    private fun onHealthChange(previous: HealthState, current: HealthState, reading: HealthSample) {
        val batteryPausePct = HealthProtocol.configOf(graph.settings.current).batteryPausePercent
        Axis.entries.filter { previous.level(it) != current.level(it) }.forEach {
            graph.diagnostics.healthState(it, previous.level(it), current.level(it), reading, current, batteryPausePct)
        }
        if (previous.cap != current.cap) lenses.recorders.forEach { it.setCap(current.cap) }
        if (::alerts.isInitialized) alerts.onHealth(current, previous)
        if (previous.cap != current.cap || previous.capReason != current.capReason) {
            val requested = graph.settings.current.recordingMode
            graph.diagnostics.recordingCap(
                current, requested, HealthProtocol.effectiveMode(requested, current.cap), reading.batteryTempC,
            )
        }
        // The window and the capture request are main-thread objects. A thermal callback
        // arrives on the IO scope that sampled it.
        val secondaryAllowanceChanged = previous.secondaryAllowed != current.secondaryAllowed
        lifecycleScope.launch {
            throttle.onHealth(current, reading)
            if (secondaryAllowanceChanged) lenses.reconcileSecond(SecondLens.HEALTH)
        }
    }

    private fun onTailnet(alert: TailnetAlert) {
        if (::alerts.isInitialized) alerts.onTailnet(alert)
    }

    private suspend fun revertTimedRecording() {
        val current = graph.settings.current
        val target = RecordingTimer.dueMode(current.recordingRevert, System.currentTimeMillis()) ?: return
        graph.diagnostics.recordingReverted(current.recordingMode, target, current.recordingRevert.atMs)
        graph.settings.update {
            setRecordingMode(target)
            clearRecordingRevert()
        }
    }

    private suspend fun sampleHardware() {
        runCatching { hardware.sample() }.onFailure {
            Log.w(TAG, "hardware sample failed", it)
            graph.diagnostics.error("hardware_sample", it.message)
        }
    }

    private fun sampleTailnet() {
        if (!::alerts.isInitialized) return
        runCatching { tailnet.sample() }.onFailure {
            Log.w(TAG, "tailnet sample failed", it)
            graph.diagnostics.error("tailnet_sample", it.message)
        }
    }

    private fun statusFromPipeline() {
        server?.statusProvider?.detectorFps = lenses.primary.detection.framesPerSecond
    }

    private fun watchFrames() {
        val framesPerSecond = recovery.watch()
        server?.statusProvider?.captureFps = framesPerSecond
    }

    private inner class RecoveryHost : CaptureRecovery.Host {
        override val privacyOn get() = privacyOn()
        override val feed
            get() = lenses.all.firstOrNull()?.capture?.let {
                CaptureRecovery.Feed(it.running, it.frameCount, it.lastCameraErrorCode)
            }

        override fun setBlind(blind: Boolean) { CameraService.blind.value = blind }

        override fun openResumeWindow(): Boolean = Settings.canDrawOverlays(this@CameraService) &&
            runCatching { startActivity(ResumeCameraActivity.intent(this@CameraService)) }
                .onFailure { Log.w(TAG, "could not open the resume activity", it) }
                .isSuccess

        override fun showPaused() = notifications.showPaused()
        override fun cancelPaused() = notifications.cancelPaused()
        override fun enterForeground() = notifications.enterForeground(liveViewer.value)

        override suspend fun restartCapture() {
            live.end(Bye.Reason.CAMERA_DISABLED, "restarting capture")
            lenses.restart()
        }

        override fun logBlind(errorCode: Int?) =
            graph.diagnostics.cameraBlind(errorCode, errorCode?.let(CameraXVideoCapturer::errorName))

        override fun logRecovered() = graph.diagnostics.cameraRecovered()
        override fun logError(where: String, message: String?) = graph.diagnostics.error(where, message)
    }

    /**
     * Arming is a setting a viewer can change over RPC, so the recorder follows the
     * setting rather than the call site that happened to change it.
     */
    private fun observeArming() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.armed }.distinctUntilChanged().collect { armed ->
                lenses.recorders.forEach { it.setArmed(armed) }
            }
        }
    }

    private fun observeOsd() {
        lifecycleScope.launch {
            graph.settings.settings
                .map { it.osd to it.alias }
                .distinctUntilChanged()
                .collect { (enabled, alias) ->
                    lenses.captures.forEach { it.setOsd(enabled, alias) }
                }
        }
    }

    private fun observeLens() {
        lifecycleScope.launch {
            graph.settings.settings
                .map { LensSelections.primaryOf(it) to it.lens.secondaryList.toList() }
                .distinctUntilChanged()
                .collect { (primaryId, _) ->
                    lenses.selectPrimary(primaryId)
                    lenses.reconcileSecond(SecondLens.SELECTION)
                }
        }
    }

    private fun observeQuality() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.qualityTier }.distinctUntilChanged().collect { tier ->
                val clamped = CaptureQuality.clamp(tier, CapabilityProvider.resolutions(this@CameraService))
                if (clamped != tier) {
                    graph.settings.update { setQualityTier(clamped) }
                } else {
                    lenses.applyQuality(clamped)
                    live.applyScale()
                }
            }
        }
    }

    private inner class LensHost : LensPipelines.Host {
        override val privacyOn get() = privacyOn()
        override val healthAllowsSecond get() = hardware.state.secondaryAllowed
        override val recordingCap get() = hardware.state.cap
        override val powerSaving get() = this@CameraService.powerSaving.isEngaged
        override val liveMedia get() = live.media

        /** A throttled live session holds the capture down; the throttle restores the format on release. */
        override fun holdsFormat(next: ContinuousCapture.Format) = throttle.offerFormat(next)

        override fun publishSecondPaused(paused: Boolean) {
            secondaryPaused = paused
            server?.statusProvider?.secondaryPaused = paused
        }

        override fun onMotion() = this@CameraService.powerSaving.release(PowerSavingReason.MOTION)

        override fun onDetection(
            from: LensPipeline,
            detections: List<DetectionPipeline.LabelledDetection>,
            thumbnailJpeg: ByteArray?,
            atMs: Long,
        ) {
            if (detections.isNotEmpty()) this@CameraService.powerSaving.release(PowerSavingReason.DETECTION)
            from.recorder.onDetection(detections, atMs)
            if (detections.isEmpty()) return
            alerts.onDetection(
                detections.map { it.category },
                clipId = "",
                thumbnailJpeg = thumbnailJpeg,
                lens = if (lenses.secondary == null) null else LensSelections.labelOf(from.lensId),
            )
            spotlight.onDetection(from)
        }

        override fun onManualResult(written: ClipRecorder.Written) = tellViewer(written)
    }

    private fun observeHardwareProtection() {
        lifecycleScope.launch {
            graph.settings.settings.map { HealthProtocol.configOf(it) }.distinctUntilChanged().collect {
                hardware.configure(it)
            }
        }
    }

    private fun observeRecordingMode() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.recordingMode }.distinctUntilChanged().collect { mode ->
                lenses.recorders.forEach { it.setMode(mode) }
            }
        }
    }

    private fun observeSoundSettings() {
        lifecycleScope.launch {
            graph.settings.settings
                .map { it.microphone to it.soundDetection.enabled }
                .distinctUntilChanged()
                .collect { (microphone, _) ->
                    live.media?.setMicrophoneEnabled(microphone)
                    audioDetection.sync()
                }
        }
    }

    /**
     * A manual clip closed. Tell the viewer watching live — the usual requester — its id,
     * so it need not poll the list. If nobody is live the id is simply found in the list.
     */
    private fun tellViewer(written: ClipRecorder.Written) {
        val peer = live.viewer ?: return
        graph.scope.launch {
            runCatching {
                peer.rpc.notify(
                    RpcMessage.Service.SESSION,
                    Controls.Session.MANUAL_RECORD_RESULT,
                    com.homecam.proto.ManualRecordResult.newBuilder()
                        .setClipId(written.id)
                        .setStartedAtMs(written.startedAtMs)
                        .setDurationMs(written.durationMs)
                        .build()
                        .toByteString(),
                )
            }.onFailure { Log.w(TAG, "manual-record result not delivered", it) }
        }
    }

    // ------------------------------------------------------- MediaController

    override suspend fun startSession(connectionId: String, config: SessionConfig): SessionStatus =
        live.open({ server?.connection(connectionId) }, config)

    override suspend fun sessionStatus(viewerFingerprint: String): SessionStatus = live.status(viewerFingerprint)

    private inner class LiveHost : LiveView.Host {
        override val primaryLensId get() = LensSelections.primaryOf(graph.settings.current)
        override val primaryCapture get() = lenses.primary.capture
        override val secondary get() = lenses.secondaryVideo
        override val bitrateCapBps get() = throttle.bitrateCapBps
        override fun refusePrivate() = this@CameraService.refusePrivate()
        override fun onStarted() = throttle.onSessionOpen()

        override fun onWatching(viewer: SignalingServer.PeerSession) {
            powerSaving.release(PowerSavingReason.VIEWER)
            audioDetection.setLive(true)
            showLive(viewer.label)
            alerts.onSessionStarted(viewer.label, viewer.fingerprint)
        }

        override fun onEnded() {
            if (::throttle.isInitialized) throttle.onSessionClose()
            audioDetection.setLive(false)
            showLive(null)
        }
    }

    override fun setTorch(on: Boolean) = spotlight.setTorch(on)

    override fun setZoom(ratio: Float) = lenses.primary.let { zoomLock.setZoom(it.capture, it.lensId, ratio) }

    override fun setFocus(x: Float, y: Float, auto: Boolean) = lenses.primary.capture.setFocus(x, y, auto)

    private fun storeZoomLock(edit: (ZoomInLock) -> ZoomInLock?) {
        graph.scope.launch {
            graph.settings.update { edit(zoomInLock)?.let(::setZoomInLock) }
        }
    }

    private fun observeZoomLock() {
        lifecycleScope.launch {
            graph.settings.settings
                .map { it.zoomInLock.enabled }
                .distinctUntilChanged()
                .collect { enabled -> zoomLock.onSetting(enabled, lenses.all.map { it.capture to it.lensId }) }
        }
    }

    private fun observeLowLight() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.lowLight }.distinctUntilChanged().collect { enabled ->
                lenses.primary.capture.setLowLight(enabled)
            }
        }
    }

    /** Absent reads as on: a camera that has never been told otherwise keeps saving power. */
    private fun autoPowerSavingEnabled(): Boolean {
        val settings = graph.settings.current
        return !settings.hasAutoPowerSaving() || settings.autoPowerSaving.enabled
    }

    private fun observeAutoPowerSaving() {
        lifecycleScope.launch {
            graph.settings.settings
                .map { !it.hasAutoPowerSaving() || it.autoPowerSaving.enabled }
                .distinctUntilChanged()
                .collect { powerSaving.setEnabled(it) }
        }
    }

    override fun setLiveLenses(shown: List<String>) {
        live.media?.setShown(shown)
    }

    override suspend fun setResolution(resolution: com.homecam.proto.Resolution): SessionStatus =
        live.setResolution(resolution)

    override fun setOrientation(degrees: Int) = rotation.setByHand(degrees)

    private fun observeRotation() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.rotation }.distinctUntilChanged().collect(rotation::onSetting)
        }
    }

    override suspend fun snapshot(): com.homecam.proto.Snapshot {
        refusePrivate()
        val capture = lenses.primary.capture
        val jpeg = capture.snapshotJpeg()
            ?: throw com.homecam.core.rpc.RpcException(
                com.homecam.proto.RpcError.Code.UNAVAILABLE, "capture is not running",
            )
        return com.homecam.proto.Snapshot.newBuilder()
            .setJpeg(com.google.protobuf.ByteString.copyFrom(jpeg))
            .setWidth(capture.format.width)
            .setHeight(capture.format.height)
            .build()
    }

    override fun recordManually(seconds: Int, start: Boolean) {
        if (start) refusePrivate()
        if (start && lenses.primary.recorder.manualRecordingRefused) {
            throw com.homecam.core.rpc.RpcException(
                com.homecam.proto.RpcError.Code.UNAVAILABLE,
                "Recording is paused: ${HealthProtocol.describeCause(hardware.state.capReason)}",
            )
        }
        if (start) {
            powerSaving.release(PowerSavingReason.MANUAL_CLIP)
            lenses.recorders.forEach { it.recordManually(seconds) }
        } else {
            lenses.recorders.forEach { it.stopManual() }
        }
    }

    override fun setSiren(on: Boolean, seconds: Int, by: Actor?) = responses.setSiren(on, seconds, by)

    /** Manual use is audited but not alerted. */
    override fun setSpotlight(on: Boolean, by: Actor?) = spotlight.set(on, by)

    private fun recordResponseAction(detail: String, by: Actor?) {
        graph.scope.launch {
            graph.audit.record(
                AuditEvent.Kind.RESPONSE_ACTION,
                viewerFingerprint = by?.fingerprint.orEmpty(),
                viewerLabel = by?.label.orEmpty(),
                sourceIp = by?.sourceIp.orEmpty(),
                detail = detail,
            )
        }
    }

    /**
     * A mask edited while somebody is watching has to take effect on that stream, not the
     * next one — the whole point is that the pixels never leave. Only the lens that was
     * edited changes; the other keeps the mask it is already applying.
     */
    override fun setPrivacyMask(lensId: String, mask: PrivacyMask) {
        lenses.all.filter { it.lensId == lensId }.forEach { it.capture.setPrivacyMask(mask) }
    }

    // ------------------------------------------------ SignalingServer.Listener

    override fun onAuthenticated(session: SignalingServer.PeerSession) = Unit

    override fun onOffer(session: SignalingServer.PeerSession, sdp: Sdp) = Unit

    override fun onAnswer(session: SignalingServer.PeerSession, sdp: Sdp) = live.onAnswer(session, sdp)

    override fun onCandidate(session: SignalingServer.PeerSession, candidate: Candidate) =
        live.onCandidate(session, candidate)

    override fun onClosed(session: SignalingServer.PeerSession, reason: Bye.Reason) =
        live.onConnectionClosed(session, reason)

    private fun privacyOn(): Boolean = ::graph.isInitialized && graph.settings.current.privacyMode

    private fun refusePrivate() {
        if (!privacyOn()) return
        throw RpcException(RpcError.Code.FAILED_PRECONDITION, "CAMERA_DISABLED: ${PRIVACY_DETAIL}")
    }

    /** A stored flag is not a change until it differs from what this process already applied. */
    private fun observePrivacy() {
        lifecycleScope.launch {
            graph.settings.settings.map { it.privacyMode }.distinctUntilChanged().collect { on ->
                val source = privacyChangeSource.also { privacyChangeSource = PRIVACY_SOURCE_LOCAL }
                if (on == privacyApplied) return@collect
                privacyApplied = on
                graph.diagnostics.privacyMode(on, source)
                if (on) enterPrivacy() else resumeFromPrivacy()
            }
        }
    }

    private suspend fun enterPrivacy() {
        live.end(Bye.Reason.CAMERA_DISABLED, PRIVACY_DETAIL)
        lenses.enterPrivacy()
        if (::audioDetection.isInitialized) audioDetection.setPrivacy(true)
        recovery.forget()
        showLive(null)
    }

    private fun resumeFromPrivacy() {
        lenses.leavePrivacy()
        if (!privacyOn()) {
            if (::audioDetection.isInitialized) audioDetection.setPrivacy(false)
            lenses.reconcileSecond(SecondLens.PRIVACY)
        }
        showLive(liveViewer.value)
    }

    /** True when any lens still has the camera open. */
    fun captureRunning(): Boolean = ::lenses.isInitialized && lenses.captures.any { it.running }

    /** Frames delivered since this process opened the pipelines. Stopping capture does not reset it. */
    fun deliveredFrames(): Long =
        if (::lenses.isInitialized) lenses.captures.sumOf { it.frameCount } else 0L

    companion object {
        private const val TAG = "CameraService"
        private const val ROLLOVER_TICK_MS = 2_000L

        // 15 ticks of 2 s: a reading every 30 s is plenty for a trend measured in minutes.
        private const val HARDWARE_SAMPLE_EVERY_TICKS = 15
        private const val SHUTDOWN_GRACE_MS = 1_000
        private const val SERVER_RETRY_MS = 5_000L
        private const val ACTION_RESUME_CAPTURE = "com.homecam.app.camera.RESUME_CAPTURE"
        // ROLLOVER_TICK_MS is 2s, so 150 ticks ≈ a heartbeat every 5 minutes.
        private const val HEARTBEAT_EVERY_TICKS = 150

        /**
         * Set by whoever asks for the start, so the diagnostics log says how it came up. A
         * new process that nobody in it asked for is Android restarting the sticky service
         * after killing it.
         */
        @Volatile var startReason: String = "system"

        const val PRIVACY_DETAIL = "privacy mode"
        const val PRIVACY_SOURCE_LOCAL = "local"
        const val PRIVACY_SOURCE_VIEWER = "viewer"

        /** Set before a settings write publishes, so the observer can say who changed it. */
        @Volatile var privacyChangeSource: String = PRIVACY_SOURCE_LOCAL

        @Volatile var runningInstance: CameraService? = null
            private set

        private val running = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = running.asStateFlow()

        private val blind = MutableStateFlow(false)
        val isBlind: StateFlow<Boolean> = blind.asStateFlow()

        /** Invoked once the service has entered the foreground, so the calling window can close. */
        @Volatile private var whenResumed: (() -> Unit)? = null

        private val liveViewer = MutableStateFlow<String?>(null)

        /** §2.7: the camera device says on its own screen when somebody is watching. */
        val liveViewerLabel: StateFlow<String?> = liveViewer.asStateFlow()

        fun start(context: Context) = launch(context, action = null)

        /**
         * Asks a running service to re-enter the foreground and restart capture, or
         * starts it when it is not running. [done] runs after that has happened, so a
         * caller that is itself the visible window can stay up until then.
         */
        fun resume(context: Context, done: () -> Unit = {}) {
            // Always through startForegroundService, even when the service is already up:
            // that call, made while the caller is visible, is what Android re-evaluates
            // camera access on — a repeat startForeground from inside the service is not.
            whenResumed = done
            runCatching { launch(context, ACTION_RESUME_CAPTURE) }
                .onFailure { error ->
                    Log.w(TAG, "could not start the camera service", error)
                    whenResumed = null
                    done()
                    BootReceiver.warnStopped(context, "Camera is not running")
                }
        }

        private fun launch(context: Context, action: String?) {
            val intent = Intent(context, CameraService::class.java)
            if (action != null) intent.action = action
            context.startForegroundService(intent)
        }

        fun stop(context: Context) = context.stopService(Intent(context, CameraService::class.java))
    }
}
