package com.fancywan.fabriclink.api

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocketFactory
import org.json.JSONException
import org.json.JSONObject

/** An error for the UI: a stable [code] (localised) and English detail. */
/** [detail] fills in the message (in_use_elsewhere: the other device's name). */
class AppError(val code: String, override val message: String, val retryAfterSeconds: Long? = null, val detail: String? = null) : Exception(message)

data class Node(val id: String, val name: String, val type: String, val config: String, val updatedAt: String)

data class Profiles(
    val enterprise: String,
    val nodes: List<Node>,
    val migrationBaseUrl: String?,
    /** Whether this enterprise asks clients to report usage. */
    val telemetry: Boolean = false,
)

/** What the app needs from the client API (an interface so tests can replace it). */
interface ProfilesApi {
    fun fetchProfiles(base: String, enterprise: String): Profiles
    fun fetchWithFallback(base: String, previous: String?, enterprise: String): Profiles
}

/**
 * Client API (api/openapi.yaml): POST {base}/client/v1/profiles.
 * TLS is verified against the system trust store; there is no way to skip it.
 * [socketFactory] is for tests only.
 */
class ClientApi(private val socketFactory: SSLSocketFactory? = null) : ProfilesApi {

    override fun fetchProfiles(base: String, enterprise: String): Profiles {
        val root = normalizeBase(base)
        val conn = try {
            URL("$root/client/v1/profiles").openConnection() as HttpsURLConnection
        } catch (e: ClassCastException) {
            throw AppError("invalid_server", "not an https URL: $base")
        }
        socketFactory?.let { conn.sslSocketFactory = it }
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.outputStream.use { it.write(JSONObject().put("enterprise", enterprise).toString().toByteArray()) }
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            if (status in 200..299) return parseProfiles(body)
            throw errorFor(status, body, conn.getHeaderField("Retry-After"))
        } catch (e: AppError) {
            throw e
        } catch (e: IOException) {
            throw transportError(e)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetches from [base]; when it cannot be reached at all (network error)
     * and a pre-migration address is known, tries that one instead.
     */
    override fun fetchWithFallback(base: String, previous: String?, enterprise: String): Profiles =
        try {
            fetchProfiles(base, enterprise)
        } catch (e: AppError) {
            if (previous != null && e.code.startsWith("network_")) fetchProfiles(previous, enterprise) else throw e
        }

    companion object {
        /** Accepts only https:// base URLs and trims a trailing slash. */
        fun normalizeBase(base: String): String {
            val b = base.trim().trimEnd('/')
            val ok = try {
                val u = URL(b)
                u.protocol == "https" && !u.host.isNullOrEmpty()
            } catch (e: Exception) {
                false
            }
            if (!ok) throw AppError("invalid_server", "not an https URL: $base")
            return b
        }

        internal fun parseProfiles(body: String): Profiles = try {
            val o = JSONObject(body)
            val arr = o.getJSONArray("nodes")
            val nodes = (0 until arr.length()).map { arr.getJSONObject(it) }
                // Clients ignore tunnel types they do not support.
                .filter { it.getString("type") == "openvpn" }
                .map { Node(it.getString("id"), it.getString("name"), it.getString("type"), it.getString("config"), it.getString("updated_at")) }
            val migration = o.optJSONObject("migration")?.optString("base_url")?.takeIf {
                runCatching { normalizeBase(it) }.isSuccess
            }
            Profiles(o.getString("enterprise"), nodes, migration, o.optBoolean("telemetry", false))
        } catch (e: JSONException) {
            throw AppError("invalid_response", "unexpected response: ${e.message}")
        }

        internal fun errorFor(status: Int, body: String, retryAfter: String?): AppError {
            val detail = runCatching { JSONObject(body).getJSONObject("error") }.getOrNull()
            val code = detail?.optString("code")
            val message = detail?.optString("message") ?: ""
            return when {
                status == HttpURLConnection.HTTP_NOT_FOUND && code == "enterprise_not_found" -> AppError("enterprise_not_found", message)
                status == 429 -> AppError("source_blocked", message.ifEmpty { "too many requests" }, retryAfter?.trim()?.toLongOrNull())
                detail != null -> AppError("server_error", "$status $code: $message")
                else -> AppError("server_error", "HTTP $status")
            }
        }

        internal fun transportError(e: IOException): AppError {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause is SSLHandshakeException || cause is SSLPeerUnverifiedException ||
                    cause is CertPathValidatorException || cause is CertificateException
                ) {
                    return AppError("tls_untrusted", e.toString())
                }
                cause = cause.cause
            }
            return if (e is SocketTimeoutException) AppError("network_timeout", e.toString())
            else AppError("network_unreachable", e.toString())
        }
    }
}
