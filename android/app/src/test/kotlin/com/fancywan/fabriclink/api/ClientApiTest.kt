package com.fancywan.fabriclink.api

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ClientApiTest {
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val server = MockWebServer()
    private val trusting = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

    @Before
    fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun base() = "https://localhost:${server.port}"
    private fun api() = ClientApi(trusting.sslSocketFactory())
    private fun respond(code: Int, body: String, vararg headers: Pair<String, String>) {
        val b = MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json")
        headers.forEach { b.addHeader(it.first, it.second) }
        server.enqueue(b.build())
    }

    private fun code(block: () -> Unit): String =
        try {
            block(); fail("expected an error"); ""
        } catch (e: AppError) {
            e.code
        }

    @Test
    fun fetchesNodesAndMigration() {
        respond(200, """{"enterprise":"Acme0001","nodes":[
            {"id":"1b4e28ba-2fa1-11d2-883f-0016d3cca427","name":"SG","type":"openvpn","config":"client\n","updated_at":"2026-12-01T00:00:00Z"},
            {"id":"2b4e28ba-2fa1-11d2-883f-0016d3cca427","name":"WG","type":"wireguard","config":"x","updated_at":"2026-12-01T00:00:00Z"}],
            "migration":{"base_url":"https://new.example.com"}}""")
        val p = api().fetchProfiles(base(), "Acme0001")
        assertEquals(1, p.nodes.size)
        assertEquals("SG", p.nodes[0].name)
        assertEquals("https://new.example.com", p.migrationBaseUrl)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/client/v1/profiles", req.url.encodedPath)
        assertEquals("""{"enterprise":"Acme0001"}""", req.body?.utf8())
    }

    @Test
    fun untrustedCertificateIsRejected() {
        respond(200, "{}")
        assertEquals("tls_untrusted", code { ClientApi().fetchProfiles(base(), "Acme0001") })
    }

    @Test
    fun mapsNotFoundAndBlocked() {
        respond(404, """{"error":{"code":"enterprise_not_found","message":"enterprise not found"}}""")
        assertEquals("enterprise_not_found", code { api().fetchProfiles(base(), "Nope0000") })
        respond(429, """{"error":{"code":"source_blocked","message":"blocked"}}""", "Retry-After" to "1800")
        try {
            api().fetchProfiles(base(), "Nope0000")
            fail("expected source_blocked")
        } catch (e: AppError) {
            assertEquals("source_blocked", e.code)
            assertEquals(1800L, e.retryAfterSeconds)
        }
    }

    @Test
    fun fallsBackToPreviousAddressOnlyWhenUnreachable() {
        respond(200, """{"enterprise":"Acme0001","nodes":[]}""")
        val p = api().fetchWithFallback("https://127.0.0.1:1", base(), "Acme0001")
        assertEquals("Acme0001", p.enterprise)
        assertNull(p.migrationBaseUrl)
        respond(404, """{"error":{"code":"enterprise_not_found","message":"x"}}""")
        assertEquals("enterprise_not_found", code { api().fetchWithFallback(base(), "https://127.0.0.1:1", "Acme0001") })
    }

    @Test
    fun insecureAndUnreachableServers() {
        assertEquals("invalid_server", code { ClientApi.normalizeBase("http://example.com") })
        assertEquals("https://example.com", ClientApi.normalizeBase("https://example.com/"))
        assertEquals("network_unreachable", code { api().fetchProfiles("https://127.0.0.1:1", "x") })
    }
}
