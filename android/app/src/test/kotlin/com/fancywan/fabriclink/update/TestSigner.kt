package com.fancywan.fabriclink.update

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom
import java.util.Base64

/**
 * A throwaway minisign key that writes keys and signatures the way
 * `tauri signer` does (base64 of the minisign file text).
 */
class TestSigner(val keyId: ByteArray = ByteArray(8).also { SecureRandom().nextBytes(it) }) {
    private val sk = Ed25519PrivateKeyParameters(SecureRandom())
    private val b64 = Base64.getEncoder()

    private fun ed(message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, sk)
        update(message, 0, message.size)
        generateSignature()
    }

    val publicKeyText: String
        get() = "untrusted comment: minisign public key: test\n" +
            b64.encodeToString(byteArrayOf('E'.code.toByte(), 'd'.code.toByte()) + keyId + sk.generatePublicKey().encoded) + "\n"

    /** As in tauri.conf / updater.pub: base64 of the key file. */
    val publicKey: String get() = b64.encodeToString(publicKeyText.toByteArray())

    fun signatureText(data: ByteArray, prehashed: Boolean = true, trusted: String = "timestamp:1796108102\tfile:test.apk"): String {
        val message = if (prehashed) Blake2bDigest(512).run {
            update(data, 0, data.size)
            ByteArray(64).also { doFinal(it, 0) }
        } else data
        val sig = ed(message)
        val alg = byteArrayOf('E'.code.toByte(), (if (prehashed) 'D' else 'd').code.toByte())
        val global = ed(sig + trusted.toByteArray())
        return "untrusted comment: signature from tauri secret key\n" +
            b64.encodeToString(alg + keyId + sig) + "\n" +
            "trusted comment: $trusted\n" +
            b64.encodeToString(global) + "\n"
    }

    /** As in latest.json: base64 of the signature file. */
    fun sign(data: ByteArray, prehashed: Boolean = true): String = b64.encodeToString(signatureText(data, prehashed).toByteArray())
}
