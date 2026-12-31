package com.alondra1.app.data.sync

import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.ApiException
import com.alondra1.app.auth.SessionStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The user's sync preference (settings namespace `sync.preferences`, per user and space): Adaptive (the default) or
 * Real-time, and the regular interval in minutes. This is what the person chose; the server's effective policy is
 * separate and never written back here.
 */
data class SyncPreference(val mode: Mode = Mode.ADAPTIVE, val intervalMinutes: Int = DEFAULT_MINUTES) {
    enum class Mode(val wire: String) { ADAPTIVE("Adaptive"), REALTIME("Realtime") }

    fun toJson(): JsonObject = buildJsonObject { put("mode", mode.wire); put("intervalMinutes", intervalMinutes) }

    companion object {
        val INTERVALS = listOf(5, 15, 30, 60)
        const val DEFAULT_MINUTES = 15

        /** Missing or unknown values give the defaults (as on the server). */
        fun fromJson(data: JsonObject?): SyncPreference {
            val mode = (data?.get("mode") as? JsonPrimitive)?.contentOrNull
            val minutes = (data?.get("intervalMinutes") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            return SyncPreference(
                if (mode.equals("Realtime", ignoreCase = true)) Mode.REALTIME else Mode.ADAPTIVE,
                minutes?.takeIf { it in INTERVALS } ?: DEFAULT_MINUTES,
            )
        }
    }
}

/** Reads and writes `/v1/config/user/sync.preferences` with optimistic concurrency (If-Match). */
class SyncPreferencesStore(private val api: ApiClient, private val session: SessionStore) {
    data class Stored(val preference: SyncPreference, val version: Long)

    private val path = "/v1/config/user/sync.preferences"

    /** The stored preference, or null when this server or space does not offer it (older backend). */
    suspend fun load(): Stored? {
        val tenant = session.state.value.tenantId ?: return null
        return try {
            parse(api.call("GET", path, tenant = tenant))
        } catch (e: ApiException) {
            if (e.isNetwork || e.status >= 500 || e.status == 429 || e.status == 401) throw e
            null // 404 / 422: the namespace is unknown here
        }
    }

    /**
     * Saves [preference] over [version]. When another device saved in between (409), the person's choice still wins: it
     * is written once more over the version the server reported.
     */
    suspend fun save(preference: SyncPreference, version: Long): Stored {
        val tenant = session.state.value.tenantId ?: throw ApiException(409, "TENANT_REQUIRED", "Choose a space first.")
        val body = buildJsonObject { put("data", preference.toJson()) }
        return try {
            parse(api.call("PUT", path, body, tenant, mapOf("If-Match" to "\"$version\"")))
        } catch (e: ApiException) {
            if (e.code != "VERSION_CONFLICT") throw e
            val current = (e.body?.get("current") as? JsonObject)?.get("version")?.let { (it as? JsonPrimitive)?.longOrNull }
                ?: load()?.version ?: throw e
            parse(api.call("PUT", path, body, tenant, mapOf("If-Match" to "\"$current\"")))
        }
    }

    private fun parse(doc: JsonObject) = Stored(SyncPreference.fromJson(doc["data"] as? JsonObject),
        (doc["version"] as? JsonPrimitive)?.longOrNull ?: 0)
}
