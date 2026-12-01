package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.ClientApi
import org.json.JSONException
import org.json.JSONObject

/** A release newer than the running one, from the update manifest. */
data class UpdateInfo(
    val version: String,
    val notes: String? = null,
    val pubDate: String? = null,
    val url: String,
    val signature: String,
) {
    fun toJson(): JSONObject = JSONObject().put("version", version).put("notes", notes).put("pub_date", pubDate)
        .put("url", url).put("signature", signature)

    companion object {
        fun fromJson(o: JSONObject) = UpdateInfo(
            o.getString("version"), o.text("notes"), o.text("pub_date"), o.getString("url"), o.getString("signature"),
        )
    }
}

/** A string member, null when missing, empty or not a string. */
private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.ifEmpty { null }

/**
 * The desktop's `latest.json` (Tauri format): one version, and per platform the
 * installer's URL and minisign signature. Android builds use "android-arm64" and
 * "android-x86_64" (both may name the same universal APK).
 */
object UpdateManifest {
    /** Manifest key of a device whose preferred ABI is [abi]. */
    fun platformKey(abi: String?): String? = when (abi) {
        "arm64-v8a" -> "android-arm64"
        "x86_64" -> "android-x86_64"
        else -> null
    }

    private fun parseVersion(v: String): List<Long>? {
        val core = v.trim().removePrefix("v").split('-', '+').first()
        if (core.isEmpty()) return null
        return core.split('.').map { part ->
            if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
            part.toLongOrNull() ?: return null
        }
    }

    /**
     * True when [candidate] is a newer release than [current]: numeric parts
     * compared in order, pre-release and build suffixes ignored; a malformed
     * version is never newer (as on the desktop).
     */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            // A missing part sorts first, as Rust compares Vec<u64>.
            val x = a.getOrNull(i) ?: return false
            val y = b.getOrNull(i) ?: return true
            if (x != y) return x > y
        }
        return false
    }

    /**
     * The update for [platform] when the manifest offers a version newer than
     * [current]; null when there is none. Throws [AppError] "update_invalid".
     */
    fun parse(body: String, current: String, platform: String?): UpdateInfo? {
        val o = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw AppError("update_invalid", "update manifest: ${e.message}")
        }
        val version = o.text("version") ?: throw AppError("update_invalid", "update manifest: no version")
        val platforms = o.opt("platforms") as? JSONObject ?: throw AppError("update_invalid", "update manifest: no platforms")
        if (!isNewer(version, current)) return null
        val entry = platform?.let { platforms.opt(it) } ?: return null
        if (entry !is JSONObject) throw AppError("update_invalid", "update manifest: bad entry for $platform")
        val url = entry.text("url") ?: throw AppError("update_invalid", "update manifest: no url for $platform")
        val signature = entry.text("signature") ?: throw AppError("update_invalid", "update manifest: no signature for $platform")
        if (runCatching { ClientApi.normalizeBase(url) }.isFailure) throw AppError("update_invalid", "the update is not served over https")
        return UpdateInfo(version, o.text("notes"), o.text("pub_date"), url, signature)
    }
}
