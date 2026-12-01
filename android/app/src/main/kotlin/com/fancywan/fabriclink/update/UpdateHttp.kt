package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.ClientApi
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** HTTPS for the manifest and the download (system trust store; [socketFactory] is for tests). */
open class UpdateHttp(private val socketFactory: SSLSocketFactory? = null) {
    companion object {
        /** Largest manifest and package accepted. */
        const val MAX_MANIFEST = 1L shl 20
        const val MAX_PACKAGE = 512L shl 20
    }

    private fun open(url: String, readTimeoutMs: Int): HttpsURLConnection {
        val u = runCatching { ClientApi.normalizeBase(url) }.getOrNull()
            ?: throw AppError("update_invalid", "not an https URL: $url")
        val conn = URL(u).openConnection() as HttpsURLConnection
        socketFactory?.let { conn.sslSocketFactory = it }
        conn.connectTimeout = 15_000
        conn.readTimeout = readTimeoutMs
        // Redirects stay on https (HttpURLConnection never follows a change of protocol).
        conn.instanceFollowRedirects = true
        return conn
    }

    private inline fun <T> request(url: String, readTimeoutMs: Int, what: String, fn: (HttpsURLConnection) -> T): T {
        val conn = open(url, readTimeoutMs)
        try {
            val status = conn.responseCode
            if (status !in 200..299) throw AppError("update_unavailable", "$what: HTTP $status")
            return fn(conn)
        } catch (e: AppError) {
            throw e
        } catch (e: IOException) {
            throw AppError("update_unavailable", "$what: $e")
        } finally {
            conn.disconnect()
        }
    }

    open fun fetchManifest(url: String): String = request(url, 30_000, "update manifest") { conn ->
        val body = conn.inputStream.use { readLimited(it, MAX_MANIFEST) }
        body.decodeToString()
    }

    /**
     * Downloads [url] into [dest], reporting (received, total) bytes; [cancelled]
     * is polled between chunks.
     */
    open fun download(url: String, dest: File, progress: (Long, Long?) -> Unit, cancelled: () -> Boolean = { false }) =
        request(url, 60_000, "download") { conn ->
            val total = conn.contentLengthLong.takeIf { it >= 0 }
            if (total != null && total > MAX_PACKAGE) throw AppError("update_invalid", "the update is too large")
            val sink = try {
                dest.outputStream()
            } catch (e: IOException) {
                throw AppError("storage", e.toString())
            }
            try {
                sink.use { out ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var received = 0L
                        while (true) {
                            if (cancelled()) throw IOException("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            received += n
                            if (received > MAX_PACKAGE) throw AppError("update_invalid", "the update is too large")
                            try {
                                out.write(buf, 0, n)
                            } catch (e: IOException) {
                                throw AppError("storage", e.toString())
                            }
                            progress(received, total)
                        }
                        if (total != null && received != total) throw IOException("download ended after $received of $total bytes")
                    }
                }
            } catch (e: Exception) {
                dest.delete()
                throw e
            }
        }

    private fun readLimited(input: java.io.InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw AppError("update_invalid", "update manifest: too large")
        }
        return out.toByteArray()
    }
}
