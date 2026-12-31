package com.alondra1.app.data.sync

import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** One Server-Sent Event of `GET /v1/sync/events` (no content: the name says what to do). */
data class SyncEvent(val type: String, val data: String = "")

/**
 * Incremental `text/event-stream` parser (WHATWG rules that matter here): `event:`, `data:` and `retry:` fields, a blank
 * line ends an event, lines starting with `:` are keepalive comments. Feed it lines; it returns a finished event or null.
 */
class SseParser {
    private var type: String? = null
    private val data = StringBuilder()
    /** The server's reconnect hint in milliseconds, once it sent one. */
    var retryMillis: Long? = null
        private set
    /** Comments (keepalives) seen. */
    var comments: Int = 0
        private set

    fun line(raw: String): SyncEvent? {
        val line = raw.removeSuffix("\r")
        if (line.isEmpty()) {
            val t = type ?: if (data.isNotEmpty()) "message" else null
            val out = t?.let { SyncEvent(it, data.toString().removeSuffix("\n")) }
            type = null; data.setLength(0)
            return out
        }
        if (line.startsWith(":")) { comments++; return null }
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
        when (field) {
            "event" -> type = value
            "data" -> data.append(value).append('\n')
            "retry" -> value.toLongOrNull()?.takeIf { it >= 0 }?.let { retryMillis = it }
        }
        return null
    }
}

/** How a stream connection ended. */
sealed interface StreamEnd {
    /** The server closed it (lifetime, shutdown) or it was cancelled: reconnect after the hint. */
    data class Closed(val retryMillis: Long?) : StreamEnd
    /** `429 SYNC_EVENTS_LIMIT` or `404 SYNC_EVENTS_UNAVAILABLE` (or another refusal with this code). */
    data class Refused(val status: Int, val code: String, val retryAfterSeconds: Long?) : StreamEnd
    /** The network or the connection broke. */
    data object Failed : StreamEnd
}

/** Opens the event stream; [onEvent] runs for every event until the stream ends. */
fun interface SyncEventSource {
    suspend fun connect(tenantId: String, onEvent: suspend (SyncEvent) -> Unit): StreamEnd
}

/** The real stream over the API client (bearer auth and refresh as for every call). */
class ApiSyncEventSource(private val api: ApiClient) : SyncEventSource {
    override suspend fun connect(tenantId: String, onEvent: suspend (SyncEvent) -> Unit): StreamEnd {
        val stream = try {
            api.openStream("/v1/sync/events", tenantId)
        } catch (e: ApiException) {
            return if (e.isNetwork) StreamEnd.Failed else StreamEnd.Refused(e.status, e.code, e.retryAfterSeconds)
        }
        val parser = SseParser()
        return coroutineScope {
            // A blocking read does not see coroutine cancellation: cancelling the call ends it (background, sign-out).
            val watcher = launch { try { awaitCancellation() } finally { stream.call.cancel() } }
            try {
                withContext(Dispatchers.IO) {
                    stream.response.use { res ->
                        val reader = res.body!!.charStream().buffered()
                        while (true) {
                            val line = reader.readLine() ?: break
                            parser.line(line)?.let { onEvent(it) }
                        }
                    }
                }
                StreamEnd.Closed(parser.retryMillis)
            } catch (e: IOException) {
                if (stream.call.isCanceled()) StreamEnd.Closed(parser.retryMillis) else StreamEnd.Failed
            } finally {
                watcher.cancel()
            }
        }
    }
}
