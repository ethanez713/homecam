package com.homecam.app.alerts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * One topic's message stream, which the push server holds open and writes a line of JSON to
 * at a time. [onLine] returns the id of the message it was given, if it was one: the next
 * [read] asks for what came after it, so an alert sent while the phone was between
 * connections is late rather than lost.
 */
class AlertStream(
    private val topicUrl: String,
    private val silenceMs: Int = SILENCE_MS,
    private val onLine: suspend (String) -> String?,
) {
    private var lastId: String? = null

    /** Returns when the server ends the stream and throws when the connection fails. */
    suspend fun read(onConnected: () -> Unit): Unit = withContext(Dispatchers.IO) {
        val since = lastId?.let { "?since=$it" }.orEmpty()
        val connection = (URL("$topicUrl/json$since").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = silenceMs
        }
        // A blocked read does not notice cancellation; losing its socket is what ends it.
        val hangUp = launch { try { awaitCancellation() } finally { connection.disconnect() } }
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("the push server answered ${connection.responseCode}")
            }
            onConnected()
            connection.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    if (line.isNotBlank()) onLine(line)?.takeIf(ID::matches)?.let { lastId = it }
                }
            }
        } catch (e: IOException) {
            ensureActive()
            throw e
        } finally {
            hangUp.cancel()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000

        // ntfy writes a keepalive line every 45 seconds, so two missed in a row is a dead connection.
        const val SILENCE_MS = 120_000

        val ID = Regex("[A-Za-z0-9]{1,64}")
    }
}
