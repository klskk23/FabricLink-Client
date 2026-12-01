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
) {
    val onboarded: Boolean get() = enterprise != null && username != null

    /**
     * Merges a fresh node list: order and content follow the server; nodes it
     * no longer lists stay, marked offline, so the user sees what went away.
     */
    fun applyProfiles(p: Profiles, now: Long): Settings {
        val fresh = p.nodes.map { CachedNode(it.id, it.name, it.type, it.config, it.updatedAt) }
        val gone = nodes.filter { old -> fresh.none { it.id == old.id } }.map { it.copy(offline = true) }
        val merged = fresh + gone
        var selected = selectedNode?.takeIf { sel -> merged.any { it.id == sel } }
        if (selected == null) selected = merged.firstOrNull { !it.offline }?.id
        return copy(nodes = merged, selectedNode = selected, lastRefresh = now)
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
