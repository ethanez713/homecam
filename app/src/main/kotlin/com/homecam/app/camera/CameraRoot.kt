package com.homecam.app.camera

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.homecam.app.AppGraph
import com.homecam.core.health.HealthProtocol
import com.homecam.app.camera.ui.AuditScreen
import com.homecam.app.camera.ui.CameraHomeScreen
import com.homecam.app.camera.ui.PairingScreen
import com.homecam.app.camera.ui.RosterScreen
import com.homecam.app.ui.NetworkActivityScreen
import com.homecam.app.ui.PermissionGate
import com.homecam.app.ui.SecondLens
import com.homecam.app.data.toRetentionLimits
import com.homecam.app.ui.cameraEgress
import com.homecam.core.audit.AuditChain
import com.homecam.core.lens.LensSelections
import com.homecam.proto.AuditEvent
import com.homecam.core.retention.ClipRef
import com.homecam.core.retention.RetentionPlanner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Who changed a setting, where the change was made on the camera's own screen.
private const val ON_THIS_CAMERA = "On the camera"
private const val STOP_TIMEOUT_MS = 10_000L

private enum class CameraScreen { HOME, ROSTER, PAIRING, LOG, NETWORK }

@Composable
fun CameraRoot(onSwitchRole: () -> Unit = {}) {
    PermissionGate(
        permissions = cameraRolePermissions(),
        rationale = "This phone is the camera. It needs the camera to see, the microphone " +
            "for two-way audio, and notifications so it can tell you when someone connects.",
    ) { CameraContent(onSwitchRole) }
}

private fun cameraRolePermissions(): List<String> = buildList {
    add(android.Manifest.permission.CAMERA)
    add(android.Manifest.permission.RECORD_AUDIO)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        add(android.Manifest.permission.POST_NOTIFICATIONS)
    }
}

@Composable
private fun CameraContent(onSwitchRole: () -> Unit) {
    val context = LocalContext.current
    val graph = remember { AppGraph.get(context) }
    val node = remember { graph.cameraNode }
    val scope = rememberCoroutineScope()

    var screen by remember { mutableStateOf(CameraScreen.HOME) }

    val settings by graph.settings.settings.collectAsState()
    val lenses = remember { CapabilityProvider.capabilities(context).lensesList }
    var probing by remember { mutableStateOf(false) }
    val roster by node.roster.collectAsState()
    val accessCount by node.accessCount.collectAsState()
    val pairing by node.pairing.collectAsState()
    val pairingPhrase by node.pairingPhrase.collectAsState()
    val serviceRunning by CameraService.isRunning.collectAsState()
    val liveViewer by CameraService.liveViewerLabel.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) canDrawOverlays = Settings.canDrawOverlays(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val projectedDays by produceState<Double?>(null, settings.recordingMode, settings.retention) {
        value = runCatching {
            val refs = graph.database.clips().all()
                .map { ClipRef(it.id, it.startedAtMs, it.sizeBytes, it.pinned) }
            RetentionPlanner.projectedRetentionDays(
                refs, settings.retention.toRetentionLimits(), System.currentTimeMillis(), context.filesDir.usableSpace,
            )
        }.getOrNull()
    }

    LaunchedEffect(Unit) {
        if (!CameraService.isRunning.value) CameraService.startReason = "manual"
        CameraService.start(context)
    }

    BackHandler(enabled = screen != CameraScreen.HOME) {
        if (screen == CameraScreen.PAIRING) node.cancelPairing()
        screen = CameraScreen.HOME
    }

    when (screen) {
        CameraScreen.HOME -> CameraHomeScreen(
            alias = settings.alias,
            accessCount = accessCount,
            liveViewerLabel = liveViewer,
            serving = serviceRunning,
            armed = settings.armed,
            autoRotate = settings.rotation.auto,
            onAutoRotate = { on ->
                scope.launch {
                    val current = graph.settings.current.rotation
                    graph.settings.update { setRotation(current.toBuilder().setAuto(on).build()) }
                    graph.audit.record(
                        AuditEvent.Kind.SETTINGS_CHANGED,
                        viewerLabel = ON_THIS_CAMERA,
                        detail = "rotation",
                    )
                }
            },
            hardwareBacked = graph.identity.hardwareBacked,
            recordingMode = settings.recordingMode,
            projectedDays = projectedDays,
            onArmedChange = { armed ->
                scope.launch {
                    graph.settings.update { setArmed(armed) }
                    graph.audit.record(AuditEvent.Kind.SETTINGS_CHANGED, viewerLabel = ON_THIS_CAMERA, detail = if (armed) "armed" else "disarmed")
                }
            },
            onRecordingMode = { mode ->
                scope.launch {
                    graph.settings.update { setRecordingMode(mode); clearRecordingRevert() }
                    graph.audit.record(AuditEvent.Kind.SETTINGS_CHANGED, viewerLabel = ON_THIS_CAMERA, detail = "recording ${mode.name.lowercase()}")
                }
            },
            privacyMode = settings.privacyMode,
            onPrivacyMode = { on ->
                scope.launch {
                    CameraService.privacyChangeSource = CameraService.PRIVACY_SOURCE_LOCAL
                    graph.settings.update { setPrivacyMode(on) }
                    graph.audit.record(
                        AuditEvent.Kind.SETTINGS_CHANGED,
                        viewerLabel = ON_THIS_CAMERA,
                        detail = "privacy mode",
                    )
                }
            },
            protection = HealthProtocol.configOf(settings),
            onProtection = { protection ->
                scope.launch {
                    graph.settings.update { setHardwareProtection(protection) }
                    graph.audit.record(AuditEvent.Kind.SETTINGS_CHANGED, viewerLabel = ON_THIS_CAMERA, detail = "hardware protection")
                }
            },
            probing = probing,
            onLensProbe = {
                probing = true
                graph.scope.launch {
                    CameraService.stop(context)
                    withTimeoutOrNull(STOP_TIMEOUT_MS) { CameraService.isRunning.first { !it } }
                    runCatching { LensProbe(context).run() }
                        .onSuccess { graph.diagnostics.lensProbe(it) }
                        .onFailure { graph.diagnostics.error("lens_probe", it.message) }
                    CameraService.startReason = "manual"
                    CameraService.start(context)
                    probing = false
                }
            },
            lenses = lenses,
            lens = LensSelections.primaryOf(settings),
            onLens = { id ->
                scope.launch {
                    val pairs = ConcurrentPairs.read(context)
                    val current = graph.settings.current.lens.secondaryList.firstOrNull()
                    graph.settings.update { setLens(LensSelections.withSecondary(id, current, pairs)) }
                    graph.audit.record(AuditEvent.Kind.SETTINGS_CHANGED, viewerLabel = ON_THIS_CAMERA, detail = LensControl.AUDIT_DETAIL)
                }
            },
            secondLens = LensSelections.partner(
                LensSelections.primaryOf(settings),
                ConcurrentPairs.read(context),
                settings.lens.secondaryList.firstOrNull(),
            )?.let { partner ->
                SecondLens(
                    partnerId = partner,
                    on = settings.lens.secondaryList.contains(partner),
                    onChange = { on ->
                        scope.launch {
                            val now = graph.settings.current
                            val primaryNow = LensSelections.primaryOf(now)
                            val pairsNow = ConcurrentPairs.read(context)
                            val partnerNow = LensSelections.partner(
                                primaryNow, pairsNow, now.lens.secondaryList.firstOrNull(),
                            ) ?: return@launch
                            graph.settings.update {
                                setLens(LensSelections.withSecondary(primaryNow, if (on) partnerNow else null, pairsNow))
                            }
                            graph.audit.record(
                                AuditEvent.Kind.SETTINGS_CHANGED,
                                viewerLabel = ON_THIS_CAMERA,
                                detail = LensControl.AUDIT_DETAIL,
                            )
                        }
                    },
                )
            },
            onManage = { screen = CameraScreen.ROSTER },
            onPair = { screen = CameraScreen.PAIRING },
            onLog = { screen = CameraScreen.LOG },
            onNetwork = { screen = CameraScreen.NETWORK },
            onSwitchRole = onSwitchRole,
            canDrawOverlays = canDrawOverlays,
            onAllowOverlay = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        ),
                    )
                }
            },
        )

        CameraScreen.ROSTER -> RosterScreen(
            viewers = roster,
            sessionsIn30d = node::sessionsIn30d,
            onRevoke = { scope.launch { node.revoke(it) } },
            onRevokeAll = { scope.launch { node.revokeAll(); screen = CameraScreen.HOME } },
            onBack = { screen = CameraScreen.HOME },
        )

        CameraScreen.PAIRING -> PairingScreen(
            session = pairing,
            verificationPhrase = pairingPhrase,
            onStart = {
                if (node.startPairing(com.homecam.app.net.Signaling.DEFAULT_PORT) == null) {
                    Toast.makeText(context, "This phone is not on a network, so nothing can pair with it", Toast.LENGTH_LONG).show()
                }
            },
            onCancel = { node.cancelPairing(); node.acknowledgePhrase(); screen = CameraScreen.HOME },
            onDone = { node.acknowledgePhrase(); screen = CameraScreen.HOME },
        )

        CameraScreen.NETWORK -> {
            val alertable by produceState(0, roster.size) {
                value = graph.database.viewers().alertable().size
            }
            NetworkActivityScreen(
                entries = cameraEgress(
                    alertsRegistered = alertable > 0,
                    alertEndpoint = roster.firstOrNull { it.alertsEnabled }?.alertEndpoint.orEmpty(),
                ),
                onBack = { screen = CameraScreen.HOME },
            )
        }

        CameraScreen.LOG -> {
            val events by graph.audit.observeRecent().collectAsState(emptyList())
            val verification by produceState<AuditChain.Verification?>(null, events.firstOrNull()?.seq) {
                value = graph.audit.verify()
            }
            AuditScreen(events, verification, onBack = { screen = CameraScreen.HOME })
        }
    }
}
