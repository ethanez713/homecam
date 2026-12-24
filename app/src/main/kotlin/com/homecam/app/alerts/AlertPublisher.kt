package com.homecam.app.alerts

import android.util.Log
import com.homecam.app.data.ViewerEntity
import com.homecam.core.crypto.AlertBody
import com.homecam.core.crypto.AlertEndpoint
import com.homecam.core.crypto.IdentitySigner
import com.homecam.proto.AlertPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Posts a sealed alert to a viewer's push topic (§2.8).
 *
 * The provider receives ciphertext and a random topic name. It never learns the camera's
 * name, the label that fired, or the thumbnail. When signing, encryption or delivery fails the
 * fallback is a **content-free** ping — "check your camera" — rather than the plaintext,
 * because a degraded path that leaks is worse than a degraded path that says less.
 */
class AlertPublisher(private val camera: IdentitySigner) {

    /** The provider's HTTP status, [NOT_SENT] when nothing was posted, or [FAILED] when the post threw. */
    suspend fun publish(viewer: ViewerEntity, payload: AlertPayload): Int {
        val key = viewer.alertPublicKey
        if (!viewer.alertsEnabled || viewer.alertTopic.isBlank()) return NOT_SENT
        // Checked again here because a row written before the policy existed can hold anything.
        val endpoint = AlertEndpoint.validOrNull(viewer.alertEndpoint) ?: run {
            Log.w(TAG, "alert endpoint refused for a registered viewer: ${AlertEndpoint.hostOf(viewer.alertEndpoint)}")
            return NOT_SENT
        }

        val body = key?.let { AlertBody.seal(payload, camera, it) }
        if (key != null && body == null) Log.w(TAG, "an alert could not be signed and sealed; sending a ping instead")

        return if (body == null) {
            post(endpoint, viewer.alertTopic, CONTENT_FREE_PING.toByteArray())
        } else {
            post(endpoint, viewer.alertTopic, body)
        }
    }

    private suspend fun post(
        endpoint: String,
        topic: String,
        body: ByteArray,
    ): Int = withContext(Dispatchers.IO) {
        runCatching {
            val connection = (URL("$endpoint/$topic").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                // A redirect would send the sealed body somewhere the endpoint check never saw.
                instanceFollowRedirects = false
                doOutput = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Content-Type", "text/plain")
            }
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            connection.disconnect()
            code
        }.getOrElse {
            Log.w(TAG, "alert delivery failed", it)
            FAILED
        }
    }

    companion object {
        const val NOT_SENT = 0
        const val FAILED = -1
        fun delivered(status: Int) = status in 200..299

        private const val TAG = "AlertPublisher"
        private const val TIMEOUT_MS = 10_000
        private const val CONTENT_FREE_PING = "check your camera"
    }
}
