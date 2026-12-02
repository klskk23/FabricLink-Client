package com.fancywan.fabriclink.usage

import java.net.HttpURLConnection
import java.net.URL

/** [UsageHttp] over HttpURLConnection; HTTPS uses the system trust store. */
class UrlUsageHttp(private val userAgent: String) : UsageHttp {
    override fun post(url: String, token: String?, json: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", userAgent)
            token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            conn.outputStream.use { it.write(json.toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { s ->
                s.readNBytes(64 * 1024).decodeToString()
            } ?: ""
            return code to body
        } finally {
            conn.disconnect()
        }
    }
}
