package com.fancywan.fabriclink.store

import com.fancywan.fabriclink.api.Profiles
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** A node from the client API, kept between refreshes. */
data class CachedNode(
    val id: String,
    val name: String,
    val type: String,
    val config: String,
    val updatedAt: String,
    /** The server no longer lists this node. */
    val offline: Boolean = false,
)

/** Settings and the node cache. The VPN password is in [CredentialStore]. */
data class Settings(
    /** Client API base URL in use (after any migration). */
    val server: String? = null,
    /** The address before the last migration; tried when the new one is unreachable. */
    val previousServer: String? = null,
    val enterprise: String? = null,
    val username: String? = null,
    val selectedNode: String? = null,
    val nodes: List<CachedNode> = emptyList(),
    /** Unix seconds of the last successful refresh. */
    val lastRefresh: Long? = null,
    /** The enterprise asks for usage reports (from the last refresh). */
    val telemetry: Boolean = false,
) {
    val onboarded: Boolean get() = enterprise != null && username != null

    /**
     * Replaces the node list with the server's: order, content and membership
     * follow the server, so removed nodes disappear. Nodes keep their id, so a
     * renamed node stays selected. (`offline` only remains on nodes cached by
     * versions before 1.0.0, until the first refresh.)
     */
    fun applyProfiles(p: Profiles, now: Long): Settings {
        val fresh = p.nodes.map { CachedNode(it.id, it.name, it.type, it.config, it.updatedAt) }
        val selected = selectedNode?.takeIf { sel -> fresh.any { it.id == sel } } ?: fresh.firstOrNull()?.id
        return copy(nodes = fresh, selectedNode = selected, lastRefresh = now, telemetry = p.telemetry)
    }

    /** Follows a migration directive: later requests go to the new address. */
    fun applyMigration(baseUrl: String): Settings =
        if (server == baseUrl) this else copy(previousServer = server, server = baseUrl)

    fun toJson(): JSONObject = JSONObject().apply {
        put("server", server)
        put("previous_server", previousServer)
        put("enterprise", enterprise)
        put("username", username)
        put("selected_node", selectedNode)
        put("last_refresh", lastRefresh)
        put("telemetry", telemetry)
        put("nodes", JSONArray().apply {
            nodes.forEach {
                put(JSONObject().put("id", it.id).put("name", it.name).put("type", it.type)
                    .put("config", it.config).put("updated_at", it.updatedAt).put("offline", it.offline))
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): Settings {
            fun str(k: String) = if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
            val arr = o.optJSONArray("nodes") ?: JSONArray()
            return Settings(
                server = str("server"),
                previousServer = str("previous_server"),
                enterprise = str("enterprise"),
                username = str("username"),
                selectedNode = str("selected_node"),
                lastRefresh = if (o.isNull("last_refresh")) null else o.optLong("last_refresh"),
                telemetry = o.optBoolean("telemetry", false),
                nodes = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
                    CachedNode(it.getString("id"), it.getString("name"), it.optString("type", "openvpn"),
                        it.getString("config"), it.optString("updated_at"), it.optBoolean("offline"))
                },
            )
        }
    }
}

/** Settings in one JSON file in the app's private storage, written atomically. */
class SettingsStore(private val file: File) {
    fun load(): Settings = runCatching { Settings.fromJson(JSONObject(file.readText())) }.getOrDefault(Settings())

    fun save(s: Settings) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(s.toJson().toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "cannot save settings" }
        }
    }
}
