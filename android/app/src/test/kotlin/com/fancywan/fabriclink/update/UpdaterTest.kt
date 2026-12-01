package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The update flow against an HTTPS test server, with a throwaway key and a fake installer. */
class UpdaterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val server = MockWebServer()
    private val trusting = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val key = TestSigner()
    private val apk = ByteArray(700_000) { (it * 31).toByte() }
    private val installed = mutableListOf<ByteArray>()
    private var now = 1_000_000_000L
    private var allow = true

    @Before fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        server.start()
    }

    @After fun stop() {
        server.close()
        scope.cancel()
    }

    private fun base() = "https://localhost:${server.port}"

    private fun updater(publicKey: String = key.publicKey, url: String = "${base()}/latest.json") = Updater(
        url, publicKey, "0.1.0", "android-x86_64", File(tmp.root, "cache/updates"), File(tmp.root, "files/update.json"),
        installer = { installed += it.readBytes() }, scope = scope, io = Dispatchers.IO,
        http = UpdateHttp(trusting.sslSocketFactory()), clock = { now },
    )

    private fun manifest(version: String = "0.2.0", signature: String = key.sign(apk), url: String = "${base()}/FabricLink-$version.apk") =
        """{"version":"$version","notes":"FabricLink $version","pub_date":"2026-12-01T00:00:00Z",
            "platforms":{"android-x86_64":{"url":"$url","signature":"$signature"}}}"""

    private fun respond(body: String, code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())
    private fun respondApk(bytes: ByteArray) = server.enqueue(MockResponse.Builder().body(okio.Buffer().write(bytes)).build())

    private fun error(block: suspend () -> Unit): AppError = runBlocking {
        try {
            block(); fail("expected an error"); throw IllegalStateException()
        } catch (e: AppError) {
            e
        }
    }

    @Test fun findsDownloadsVerifiesAndHandsOver() = runBlocking {
        val u = updater()
        respond(manifest())
        val found = u.checkNow()!!
        assertEquals("0.2.0", found.version)
        assertEquals(found, u.state.value.available)
        respondApk(apk)
        u.installNow { allow }
        assertEquals(1, installed.size)
        assertArrayEquals(apk, installed[0])
        assertEquals(UpdatePhase.INSTALLING, u.state.value.phase)
        assertEquals(apk.size.toLong(), u.state.value.received)
        assertEquals(apk.size.toLong(), u.state.value.total)
        u.installFinished(null, aborted = true)
        assertEquals(UpdatePhase.IDLE, u.state.value.phase)
        assertNull(u.state.value.error)
        // The verified download is reused (and verified again).
        u.installNow { allow }
        assertEquals(2, installed.size)
        assertEquals(2, server.requestCount)
    }

    @Test fun tamperedDownloadIsDiscarded() {
        val u = updater()
        respond(manifest())
        runBlocking { u.checkNow() }
        respondApk(apk.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xff).toByte() })
        assertEquals("update_signature", error { u.installNow { allow } }.code)
        assertTrue(installed.isEmpty())
        assertEquals("update_signature", u.state.value.error?.code)
        assertEquals(UpdatePhase.IDLE, u.state.value.phase)
        assertEquals(emptyList<String>(), File(tmp.root, "cache/updates").list()!!.toList())
    }

    @Test fun signatureOfAnotherKeyIsRefused() {
        val u = updater()
        respond(manifest(signature = TestSigner().sign(apk)))
        runBlocking { u.checkNow() }
        respondApk(apk)
        val e = error { u.installNow { allow } }
        assertEquals("update_signature", e.code)
        assertTrue(e.message.startsWith("the update was signed with another key"))
        assertTrue(installed.isEmpty())
    }

    @Test fun sameOrOlderVersionIsUpToDate() = runBlocking {
        val u = updater()
        respond(manifest(version = "0.1.0"))
        assertNull(u.checkNow())
        assertTrue(u.state.value.upToDate)
        respond(manifest(version = "0.0.9"))
        assertNull(u.checkNow())
        assertEquals("update_none", error { u.installNow { allow } }.code)
        assertTrue(installed.isEmpty())
    }

    @Test fun manifestErrors() {
        val u = updater()
        respond("not json")
        assertEquals("update_invalid", error { u.checkNow() }.code)
        assertEquals("update_invalid", u.state.value.error?.code)
        respond(manifest(url = "http://localhost/FabricLink.apk"))
        assertEquals("update_invalid", error { u.checkNow() }.code)
        respond("", code = 404)
        assertEquals("update_unavailable", error { u.checkNow() }.code)
        respond(manifest())
        runBlocking { u.checkNow() }
        assertNull(u.state.value.error)
        server.enqueue(MockResponse.Builder().code(500).build())
        assertEquals("update_unavailable", error { u.installNow { allow } }.code)
        assertFalse(u.state.value.busy)
    }

    @Test fun refusedPermissionInstallsNothing() {
        val u = updater()
        respond(manifest())
        runBlocking { u.checkNow() }
        allow = false
        assertEquals("update_permission", error { u.installNow { allow } }.code)
        assertTrue(installed.isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test fun checksAtMostOnceADayAndRemembersTheResult() = runBlocking {
        respond(manifest())
        updater().checkIfDue()!!.join()
        assertEquals(1, server.requestCount)
        now += Updater.CHECK_EVERY_MS - 1
        // A new process: the last check and its result come from the store.
        val u = updater()
        assertNull(u.checkIfDue())
        assertEquals("0.2.0", u.state.value.available?.version)
        now += 1
        respond(manifest(version = "0.1.0"))
        u.checkIfDue()!!.join()
        assertEquals(2, server.requestCount)
        assertNull(u.state.value.available)
        // A failed automatic check is not shown and waits a day as well.
        now += Updater.CHECK_EVERY_MS
        respond("", code = 503)
        u.checkIfDue()!!.join()
        assertNull(u.state.value.error)
        assertNull(updater().checkIfDue())
    }

    @Test fun storedUpdateIsDroppedOnceInstalled() {
        File(tmp.root, "files").mkdirs()
        File(tmp.root, "files/update.json").writeText("""{"last_check":1,"found":{"version":"0.1.0","url":"https://a.example/x","signature":"s"}}""")
        assertNull(updater().state.value.available)
    }

    @Test fun disabledWithoutAddressOrKey() {
        assertFalse(updater(url = "").enabled)
        assertFalse(updater(publicKey = "").enabled)
        assertNull(updater(url = "").checkIfDue())
        assertEquals("update_disabled", error { updater(url = "").checkNow() }.code)
    }
}
