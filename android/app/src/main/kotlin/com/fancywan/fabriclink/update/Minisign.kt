package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.InputStream
import java.util.Base64

/**
 * Minisign signatures as `tauri signer` makes them for the desktop updater: the
 * public key and the signature are each the base64 of a minisign file (the plain
 * file text is accepted too). Both algorithms are accepted: "ED" signs the
 * BLAKE2b-512 hash of the file (what `tauri signer sign` writes), legacy "Ed" the
 * file itself. As minisign does, the trusted comment is checked with the global
 * signature. Errors are [AppError] "update_signature".
 */
object Minisign {
    class PublicKey(val keyId: ByteArray, internal val key: ByteArray) {
        val keyIdHex: String get() = hex(keyId)
    }

    class Signature(
        val prehashed: Boolean,
        val keyId: ByteArray,
        internal val signature: ByteArray,
        val trustedComment: String,
        internal val globalSignature: ByteArray,
    )

    private const val UNTRUSTED = "untrusted comment:"
    private const val TRUSTED = "trusted comment: "

    fun decodePublicKey(text: String): PublicKey {
        val line = keyLines(text, "public key").firstOrNull()
            ?: throw fail("public key: no key")
        val b = base64(line, "public key")
        if (b.size != 42 || b[0] != 'E'.code.toByte() || b[1] != 'd'.code.toByte()) throw fail("public key: not an Ed25519 minisign key")
        return PublicKey(b.copyOfRange(2, 10), b.copyOfRange(10, 42))
    }

    fun decodeSignature(text: String): Signature {
        val lines = keyLines(text, "signature")
        if (lines.size < 3) throw fail("signature: incomplete")
        val b = base64(lines[0], "signature")
        if (b.size != 74 || b[0] != 'E'.code.toByte()) throw fail("signature: unknown format")
        val prehashed = when (b[1].toInt().toChar()) {
            'D' -> true
            'd' -> false
            else -> throw fail("signature: unknown algorithm")
        }
        if (!lines[1].startsWith(TRUSTED)) throw fail("signature: no trusted comment")
        val global = base64(lines[2], "signature")
        if (global.size != 64) throw fail("signature: bad global signature")
        return Signature(prehashed, b.copyOfRange(2, 10), b.copyOfRange(10, 74), lines[1].removePrefix(TRUSTED), global)
    }

    /** Checks [data] against [signature] made by [publicKey] (both base64 or plain text). */
    fun verify(publicKey: String, data: InputStream, signature: String) {
        val pk = decodePublicKey(publicKey)
        val sig = decodeSignature(signature)
        if (!pk.keyId.contentEquals(sig.keyId)) {
            throw fail("the update was signed with another key (key id ${hex(sig.keyId)}, expected ${pk.keyIdHex})")
        }
        val message = if (sig.prehashed) blake2b(data) else data.readBytes()
        if (!ed25519(pk.key, message, sig.signature)) throw fail("the update's signature is not valid")
        val global = sig.signature + sig.trustedComment.toByteArray(Charsets.UTF_8)
        if (!ed25519(pk.key, global, sig.globalSignature)) throw fail("the signature's trusted comment is not valid")
    }

    fun verify(publicKey: String, data: ByteArray, signature: String) = verify(publicKey, data.inputStream(), signature)

    private fun ed25519(key: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        val v = Ed25519Signer()
        v.init(false, Ed25519PublicKeyParameters(key, 0))
        v.update(message, 0, message.size)
        return v.verifySignature(signature)
    }

    private fun blake2b(data: InputStream): ByteArray {
        val d = Blake2bDigest(512)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = data.read(buf)
            if (n < 0) break
            d.update(buf, 0, n)
        }
        return ByteArray(64).also { d.doFinal(it, 0) }
    }

    /**
     * The lines of a minisign file after its untrusted comment. [text] is the
     * file, the base64 of the file (Tauri), or a bare base64 key line.
     */
    private fun keyLines(text: String, what: String): List<String> {
        var t = text.trim()
        if (!t.startsWith(UNTRUSTED) && !t.contains('\n')) {
            val decoded = runCatching { Base64.getMimeDecoder().decode(t).toString(Charsets.UTF_8) }.getOrNull()
            if (decoded != null && decoded.startsWith(UNTRUSTED)) t = decoded.trim()
        }
        val lines = t.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.isEmpty()) throw fail("$what: empty")
        return if (lines[0].startsWith(UNTRUSTED)) lines.drop(1) else lines
    }

    private fun base64(s: String, what: String): ByteArray = try {
        Base64.getDecoder().decode(s.trim())
    } catch (e: IllegalArgumentException) {
        throw fail("$what: not base64")
    }

    private fun hex(b: ByteArray) = b.reversed().joinToString("") { "%02X".format(it) }

    private fun fail(message: String) = AppError("update_signature", message)
}
