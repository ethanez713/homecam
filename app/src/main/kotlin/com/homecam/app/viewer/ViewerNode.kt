package com.homecam.app.viewer

import android.os.Build
import android.util.Log
import com.homecam.app.AppGraph
import com.homecam.app.alerts.AlertKeys
import com.homecam.app.alerts.AlertPreferences
import com.homecam.app.alerts.AlertSubscriber
import com.homecam.app.net.CameraAddress
import com.homecam.app.net.CameraLink
import com.homecam.app.net.CameraLocator
import com.homecam.app.net.SignalingClient
import com.homecam.app.data.CameraEntity
import com.homecam.core.crypto.IdentityKey
import com.homecam.core.signaling.HostPort
import com.homecam.proto.AuditEvent
import com.homecam.proto.PairingInvite
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/** Everything the viewer role owns that outlives a screen: which cameras it has pinned. */
class ViewerNode(private val graph: AppGraph) {

    private val cameras = graph.database.cameras()

    val paired: StateFlow<List<CameraEntity>> = cameras.observeAll()
        .stateIn(graph.scope, SharingStarted.Eagerly, emptyList())

    /**
     * Runs the pairing handshake over the wire and, if the camera accepts, pins it.
     *
     * Pinning happens before the user confirms the phrase, because by that point the
     * camera has already added this device to its allowlist — a viewer that could not
     * reconnect would have no way to undo that. The phrase is the check on what was
     * paired, and "these don't match" is answered by forgetting the camera and revoking
     * from the camera phone (§2.3).
     */
    suspend fun pair(invite: PairingInvite): String {
        val camera = IdentityKey(invite.cameraPublicKey.toByteArray())
        val client = SignalingClient(
            identity = graph.identity,
            camera = camera,
            deviceLabel = deviceLabel(),
            host = invite.host,
            port = invite.port,
            pairingToken = invite.token.toByteArray(),
        )
        try {
            val phrase = client.connect()
            pin(invite)
            // This phone's alerts are one switch for every camera, and this camera has not heard of it.
            if (AlertPreferences.enabled(graph.app)) {
                runCatching { registerForAlerts(client.link, enabled = true, AlertPreferences.health(graph.app)) }
                    .onFailure { Log.w(TAG, "the new camera did not take the alert registration", it) }
            }
            return phrase
        } finally {
            client.close()
        }
    }

    private val alertKeys by lazy { AlertKeys(graph.app) }

    suspend fun registerForAlerts(link: CameraLink, enabled: Boolean, health: Boolean) = link.registerAlerts(
        alertPublicKey = alertKeys.publicKeySpki,
        topic = alertKeys.topic(graph.app),
        endpoint = AlertSubscriber.endpointOf(graph.app),
        enabled = enabled,
        healthAlerts = health,
    )

    private fun deviceLabel(): String = "${Build.MANUFACTURER.replaceFirstChar(Char::uppercase)} ${Build.MODEL}"

    private suspend fun pin(invite: PairingInvite) {
        val camera = IdentityKey(invite.cameraPublicKey.toByteArray())
        cameras.upsert(
            CameraEntity(
                fingerprint = camera.shortFingerprint,
                publicKey = camera.spki,
                alias = invite.cameraAlias.ifBlank { "Camera" },
                lastHost = invite.host,
                lastPort = invite.port,
                pairedAtMs = System.currentTimeMillis(),
                lastSeenMs = System.currentTimeMillis(),
            )
        )
        // Pairing again is how a camera that went back to a build without signing is heard again.
        AlertPreferences.setCameraSigns(graph.app, camera.shortFingerprint, false)
        graph.audit.record(
            AuditEvent.Kind.PAIRING_COMPLETED,
            viewerFingerprint = camera.shortFingerprint,
            viewerLabel = invite.cameraAlias,
            sourceIp = "${invite.host}:${invite.port}",
        )
    }

    suspend fun forget(fingerprint: String) {
        cameras.delete(fingerprint)
        AlertPreferences.setCameraSigns(graph.app, fingerprint, false)
        graph.audit.record(AuditEvent.Kind.VIEWER_REVOKED, viewerFingerprint = fingerprint)
    }

    suspend fun byFingerprint(fingerprint: String): CameraEntity? = cameras.byFingerprint(fingerprint)

    suspend fun setRemoteAddress(fingerprint: String, address: HostPort) =
        cameras.setRemote(fingerprint, address.host, address.port)

    /** Kept so the camera list can say what each camera was doing without connecting to it. */
    suspend fun rememberState(fingerprint: String, armed: Boolean, recordingMode: String) =
        cameras.setLastState(fingerprint, if (armed) 1 else 0, recordingMode)

    private suspend fun seen(fingerprint: String, host: String, port: Int) =
        cameras.touch(fingerprint, host, port, System.currentTimeMillis())

    /**
     * Where a pinned camera is right now. A phone that moved to a new DHCP lease is the
     * normal case, not an error, so the last address is only a first guess.
     */
    suspend fun locate(camera: CameraEntity): CameraAddress? =
        CameraLocator(graph.app)
            .locate(
                pinnedIdentitySpki = camera.publicKey,
                lastHost = camera.lastHost,
                lastPort = camera.lastPort,
                remoteHost = camera.remoteHost,
                remotePort = camera.remotePort,
            )
            ?.also { seen(camera.fingerprint, it.host, it.port) }

    /** Opens an authenticated signaling connection to a paired camera, where [locate] found it. */
    suspend fun connect(camera: CameraEntity, address: CameraAddress): SignalingClient {
        val client = SignalingClient(
            identity = graph.identity,
            camera = IdentityKey(camera.publicKey),
            deviceLabel = deviceLabel(),
            host = address.host,
            port = address.port,
        )
        client.connect()
        return client
    }

    private companion object { const val TAG = "ViewerNode" }
}
