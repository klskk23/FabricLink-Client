package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class MinisignTest {
    /**
     * The desktop's updater key (desktop/app/src-tauri/updater.pub) and its test file
     * signed with the release key by `tauri signer sign` (tests/fixtures), copied to
     * the test resources so the tests run without the desktop sources.
     */
    private fun resource(name: String) = javaClass.getResourceAsStream("/update/$name")!!.use { it.readBytes() }
    private val releaseKey = resource("updater.pub").decodeToString()
    private val sample = resource("update-sample.bin")
    private val sampleSig = resource("update-sample.bin.sig").decodeToString()

    @Test fun copiesMatchTheDesktop() {
        val desktop = File(System.getProperty("fabriclink.desktop") ?: "")
        assumeTrue("desktop sources not mounted", File(desktop, "updater.pub").isFile)
        assertEquals(File(desktop, "updater.pub").readText(), releaseKey)
        assertArrayEquals(File(desktop, "tests/fixtures/update-sample.bin").readBytes(), sample)
        assertEquals(File(desktop, "tests/fixtures/update-sample.bin.sig").readText(), sampleSig)
    }

    private fun rejected(block: () -> Unit): String =
        try {
            block(); fail("expected update_signature"); ""
        } catch (e: AppError) {
            assertEquals("update_signature", e.code)
            e.message
        }

    @Test fun acceptsTheDesktopReleaseSignature() {
        Minisign.verify(releaseKey, sample, sampleSig)
        assertTrue("tauri signs the BLAKE2b hash", Minisign.decodeSignature(sampleSig).prehashed)
        assertEquals("853809F35B4AEC30", Minisign.decodePublicKey(releaseKey).keyIdHex)
    }

    @Test fun rejectsTamperedData() {
        val tampered = sample.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertEquals("the update's signature is not valid", rejected { Minisign.verify(releaseKey, tampered, sampleSig) })
        rejected { Minisign.verify(releaseKey, sample + 0.toByte(), sampleSig) }
    }

    @Test fun rejectsAnotherKey() {
        val other = TestSigner()
        val sig = other.sign(sample)
        Minisign.verify(other.publicKey, sample, sig)
        assertTrue(rejected { Minisign.verify(releaseKey, sample, sig) }.startsWith("the update was signed with another key"))
        // Same key id, different key: the signature itself fails.
        val impostor = TestSigner(Minisign.decodePublicKey(releaseKey).keyId)
        assertEquals("the update's signature is not valid", rejected { Minisign.verify(releaseKey, sample, impostor.sign(sample)) })
    }

    @Test fun acceptsLegacyAndPlainTextForms() {
        val k = TestSigner()
        val data = "fabriclink".toByteArray()
        Minisign.verify(k.publicKey, data, k.sign(data, prehashed = false))
        Minisign.verify(k.publicKeyText, data, k.signatureText(data))
        // The bare key line, as minisign -P takes it.
        Minisign.verify(k.publicKeyText.lines()[1], data, k.sign(data))
        rejected { Minisign.verify(k.publicKey, data + 1.toByte(), k.sign(data, prehashed = false)) }
    }

    @Test fun checksTheTrustedComment() {
        val k = TestSigner()
        val data = ByteArray(1000) { it.toByte() }
        val text = k.signatureText(data)
        val forged = text.replace("file:test.apk", "file:other.apk")
        assertEquals("the signature's trusted comment is not valid", rejected { Minisign.verify(k.publicKey, data, forged) })
        val noComment = text.lines().filterNot { it.startsWith("trusted comment") }.joinToString("\n")
        rejected { Minisign.verify(k.publicKey, data, noComment) }
    }

    @Test fun rejectsMalformedInput() {
        val k = TestSigner()
        val data = byteArrayOf(1, 2, 3)
        rejected { Minisign.verify(k.publicKey, data, "") }
        rejected { Minisign.verify(k.publicKey, data, "not base64!") }
        rejected { Minisign.verify(k.publicKey, data, Base64.getEncoder().encodeToString("untrusted comment: x\nAAAA\n".toByteArray())) }
        rejected { Minisign.verify("", data, k.sign(data)) }
        rejected { Minisign.verify(Base64.getEncoder().encodeToString(ByteArray(42)), data, k.sign(data)) }
        // An unknown algorithm byte.
        val lines = k.signatureText(data).lines().toMutableList()
        val raw = Base64.getDecoder().decode(lines[1]).also { it[1] = 'X'.code.toByte() }
        lines[1] = Base64.getEncoder().encodeToString(raw)
        rejected { Minisign.verify(k.publicKey, data, lines.joinToString("\n")) }
    }
}
