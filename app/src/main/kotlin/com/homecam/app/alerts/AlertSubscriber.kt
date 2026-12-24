package com.homecam.app.alerts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.graphics.BitmapFactory
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.homecam.app.AppGraph
import com.homecam.app.BootReceiver
import com.homecam.app.MainActivity
import com.homecam.app.R
import com.homecam.core.crypto.AlertCrypto
import com.homecam.core.crypto.AlertEndpoint
import com.homecam.core.crypto.AlertSignature
import com.homecam.core.crypto.AlertVerdict
import com.homecam.core.crypto.IdentityKey
import com.homecam.core.crypto.PinnedCamera
import com.homecam.core.diagnostics.AlertKind
import com.homecam.core.diagnostics.DiagnosticsLines
import com.homecam.core.health.HealthAlertLabels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Holds the viewer's connection to its alert topic and decrypts what arrives.
 *
 * Decryption happens here rather than anywhere else in the system: the push provider, the
 * network and the notification shade all only ever see ciphertext until this service opens
 * it with a key that never left this phone (§2.8).
 *
 * Off unless the user turned alerts on, and it says plainly in its own notification that
 * it is running — a background service watching a network connection should not be
 * invisible.
 */
class AlertSubscriber : LifecycleService() {

    private lateinit var graph: AppGraph
    private lateinit var keys: AlertKeys

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph.get(this)
        keys = AlertKeys(this)
        createChannels()
        startForeground(NOTIFICATION_ID, statusNotification())
        BootReceiver.clearWarning(this)
        lifecycleScope.launch { listen() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    private suspend fun listen() {
        val stream = AlertStream("${endpointOf(this).trimEnd('/')}/${keys.topic(this)}", onLine = ::handle)
        var backoffMs = MIN_BACKOFF_MS
        while (true) {
            try {
                stream.read(onConnected = { backoffMs = MIN_BACKOFF_MS })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "alert stream dropped", e)
                graph.viewerDiagnostics.streamDrop(backoffMs)
                delay(backoffMs)
                graph.viewerDiagnostics.reconnect(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }
            // The server closed an idle stream, which is routine and needs no backing off.
            delay(MIN_BACKOFF_MS)
            graph.viewerDiagnostics.reconnect(MIN_BACKOFF_MS)
        }
    }

    /** Returns the id of the message the line carried, or null when it carried none. */
    private suspend fun handle(line: String): String? {
        val message = runCatching { JSONObject(line) }.getOrNull() ?: return null
        if (message.optString("event") != "message") return null
        surface(message)
        return message.optString("id")
    }

    private suspend fun surface(message: JSONObject) {
        val body = message.optString("message").takeIf { it.isNotBlank() } ?: return

        val repeat = seenBefore(message.optString("id"), body)
        val sealed = runCatching { Base64.decode(body, Base64.DEFAULT) }.getOrNull()
        val opened = sealed?.let { AlertCrypto.open(keys.privateKey, keys.publicKeySpki, it) }
        if (opened == null) {
            // Either the content-free fallback ping, or something we cannot read. Both
            // deserve the same non-committal nudge rather than a guess at the contents.
            record(message, repeat, DiagnosticsLines.alertKind(opened = false, firstLabel = null))
            if (!repeat) notify("homecam", CHECK_CAMERA)
            return
        }

        val verdict = judge(opened)
        if (verdict is AlertVerdict.Refused) {
            Log.w(TAG, "an alert was refused: ${verdict.reason.wire}")
            record(message, repeat, AlertKind.PING, refused = verdict.reason.wire)
            // Anyone who knows the topic can already cause this nudge with a body that does not
            // open, so it gives a forger nothing, and a mistaken refusal is still not a silence.
            if (!repeat) notify("homecam", CHECK_CAMERA)
            return
        }
        val payload = (verdict as AlertVerdict.Shown).payload
        if (verdict.signed) AlertPreferences.setCameraSigns(this, payload.cameraFingerprint, true)
        val kind = DiagnosticsLines.alertKind(opened = true, firstLabel = payload.labelsList.firstOrNull())
        record(message, repeat, kind)
        if (repeat) return
        val opensLive = kind == AlertKind.SESSION || kind == AlertKind.HEALTH
        val alias = payload.cameraAlias.ifBlank { "homecam" }
        notify(
            title = if (payload.urgent) "Urgent — $alias" else alias,
            urgent = payload.urgent,
            body = describe(payload.labelsList),
            camera = payload.cameraFingerprint,
            // A detection opens on the recording of it; a session opens on the live view.
            atMs = payload.atMs.takeIf { !opensLive } ?: 0,
            thumbnail = payload.thumbnailJpeg.takeIf { !it.isEmpty }?.toByteArray(),
        )
    }

    private suspend fun judge(opened: ByteArray): AlertVerdict {
        val alert = AlertSignature.read(opened)
        val paired = try {
            graph.database.cameras().byFingerprint(alert.claimedCamera)
        } catch (e: SQLiteException) {
            // Thrown on, it would drop the stream, and the alert would come back as a repeat.
            Log.w(TAG, "could not look up an alert's camera", e)
            null
        }
        val camera = paired?.let {
            PinnedCamera(IdentityKey(it.publicKey), signs = AlertPreferences.cameraSigns(this, it.fingerprint))
        }
        return alert.judge(keys.publicKeySpki, camera)
    }

    /**
     * An alert can arrive twice. With the same id it is a stream replay; the same sealed body
     * under a new id is the publisher's POST having been retried. Both are shown once, and the
     * log says which it was.
     */
    private fun seenBefore(id: String, body: String): Boolean {
        val now = System.currentTimeMillis()
        recent.entries.removeAll { now - it.value > DUPLICATE_WINDOW_MS }
        val bodyKey = "body:" + body.hashCode()
        val idKey = "id:$id"
        val repeated = when {
            id.isNotBlank() && idKey in recent -> "same id"
            bodyKey in recent -> "same body, new id"
            else -> null
        }
        if (id.isNotBlank()) recent[idKey] = now
        recent[bodyKey] = now
        if (repeated != null) Log.i(TAG, "dropped a repeated alert ($repeated)")
        return repeated != null
    }

    private val recent = HashMap<String, Long>()

    private fun describe(labels: List<String>): String = when {
        labels.isEmpty() -> "Something happened"
        HealthAlertLabels.isHealth(labels.first()) -> HealthAlertLabels.describe(labels.first()) ?: "The camera's health changed"
        labels.first() == SESSION_LABEL -> labels.getOrNull(1)?.let { "$it started watching" } ?: "Someone started watching"
        else -> "Detected: " + labels.groupingBy { it }.eachCount().entries
            .joinToString(", ") { (label, count) -> if (count > 1) "$label ×$count" else label }
    }

    /**
     * How long after the push server had the message this phone actually surfaced it —
     * the delay Doze adds. The server's own `time` is the
     * reference so the two phones' clocks need not agree.
     */
    private fun record(message: JSONObject, repeat: Boolean, kind: AlertKind, refused: String? = null) {
        val delayMs = DiagnosticsLines.delayMs(message.optLong("time", 0), System.currentTimeMillis())
        graph.viewerDiagnostics.alert(delayMs, repeat, kind, idleNow(), refused)
        if (!repeat && delayMs != null) {
            Log.i(TAG, "alert surfaced ${delayMs}ms after the server had it")
        }
    }

    /** Doze, or the screen off. Sampled at arrival, which is the moment a delay has to explain. */
    private fun idleNow(): Boolean {
        val power = getSystemService(PowerManager::class.java) ?: return false
        return power.isDeviceIdleMode || !power.isInteractive
    }

    private fun notify(
        title: String,
        body: String,
        thumbnail: ByteArray? = null,
        camera: String = "",
        atMs: Long = 0,
        urgent: Boolean = false,
    ) {
        val id = System.currentTimeMillis().toInt()
        val open = PendingIntent.getActivity(
            // Each alert keeps its own extras, so the request code has to differ too.
            this, id,
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_CAMERA, camera)
                .putExtra(MainActivity.EXTRA_AT_MS, atMs),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, if (urgent) URGENT_CHANNEL else ALERT_CHANNEL)
        if (urgent) builder.setCategory(Notification.CATEGORY_ALARM)
        builder.setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentIntent(open)
            .setAutoCancel(true)

        thumbnail?.let { bytes ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let {
                builder.setStyle(Notification.BigPictureStyle().bigPicture(it))
            }
        }

        getSystemService(NotificationManager::class.java)
            .notify(id, builder.build())
    }

    private fun statusNotification(): Notification {
        val builder = Notification.Builder(this, STATUS_CHANNEL)
        return builder
            .setContentTitle("Alerts on")
            .setContentText("Listening for encrypted alerts from your cameras")
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setOngoing(true)
            .build()
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, "Alerts", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(URGENT_CHANNEL, "Urgent alerts", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL, "Alert listener", NotificationManager.IMPORTANCE_MIN)
        )
    }

    companion object {
        private const val TAG = "AlertSubscriber"
        const val SESSION_LABEL = DiagnosticsLines.SESSION_LABEL
        private const val ALERT_CHANNEL = "homecam.alerts"
        private const val URGENT_CHANNEL = "homecam.alerts.urgent"
        private const val STATUS_CHANNEL = "homecam.alerts.status"
        private const val NOTIFICATION_ID = 2
        private const val CHECK_CAMERA = "Check your camera"
        private const val MIN_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 120_000L
        private const val DUPLICATE_WINDOW_MS = 60_000L

        private const val PREFS = "homecam.alerts"
        private const val KEY_ENDPOINT = "endpoint"

        /** Defaults to ntfy.sh, which needs no account and accepts an arbitrary topic. */
        const val DEFAULT_ENDPOINT = "https://ntfy.sh"

        fun endpointOf(context: Context): String = AlertEndpoint.validOrNull(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ENDPOINT, DEFAULT_ENDPOINT).orEmpty(),
        ) ?: DEFAULT_ENDPOINT

        /** False, and nothing stored, when the endpoint is not one the camera would accept. */
        fun setEndpoint(context: Context, endpoint: String): Boolean {
            val checked = AlertEndpoint.validOrNull(endpoint) ?: return false
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_ENDPOINT, checked).apply()
            return true
        }

        fun start(context: Context) {
            val intent = Intent(context, AlertSubscriber::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) = context.stopService(Intent(context, AlertSubscriber::class.java))
    }
}
