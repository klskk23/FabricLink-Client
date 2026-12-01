package com.fancywan.fabriclink.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.fancywan.fabriclink.api.AppError
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The VPN password of one account (enterprise + username). */
interface CredentialStore {
    fun save(enterprise: String, username: String, password: String)

    /** The saved password; throws `no_credentials` when there is none (or it can no longer be decrypted). */
    fun load(enterprise: String, username: String): String

    fun delete(enterprise: String, username: String)
}

/** Where encrypted entries are kept (SharedPreferences on Android). */
interface SecretEntries {
    fun get(name: String): String?
    fun put(name: String, value: String)
    fun remove(name: String)
}

/**
 * Encrypts passwords with AES-GCM under [key] (from the Android Keystore in the app);
 * each entry is "base64(iv):base64(ciphertext)" and is bound to its account as
 * associated data. Keystore failures are reported as `keychain`.
 */
class AesGcmCredentialStore(private val entries: SecretEntries, private val key: () -> SecretKey) : CredentialStore {
    @Synchronized override fun save(enterprise: String, username: String, password: String) {
        val name = entryName(enterprise, username)
        val value = guard {
            val c = Cipher.getInstance(TRANSFORMATION)
            c.init(Cipher.ENCRYPT_MODE, key())
            c.updateAAD(name.toByteArray())
            val ct = c.doFinal(password.toByteArray())
            "${b64.encodeToString(c.iv)}:${b64.encodeToString(ct)}"
        }
        guard { entries.put(name, value) }
    }

    @Synchronized override fun load(enterprise: String, username: String): String {
        val name = entryName(enterprise, username)
        val value = entries.get(name) ?: throw noCredentials()
        val parts = value.split(':')
        return try {
            require(parts.size == 2)
            val c = Cipher.getInstance(TRANSFORMATION)
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b64d.decode(parts[0])))
            c.updateAAD(name.toByteArray())
            c.doFinal(b64d.decode(parts[1])).decodeToString()
        } catch (e: Exception) {
            if (e is AEADBadTagException || e is IllegalArgumentException || e.isInvalidatedKey()) {
                // Unreadable for good (key replaced or entry damaged): ask for the password again.
                entries.remove(name)
                throw noCredentials()
            }
            throw AppError("keychain", e.toString())
        }
    }

    @Synchronized override fun delete(enterprise: String, username: String) =
        guard { entries.remove(entryName(enterprise, username)) }

    private inline fun <T> guard(fn: () -> T): T = try {
        fn()
    } catch (e: AppError) {
        throw e
    } catch (e: Exception) {
        throw AppError("keychain", e.toString())
    }

    private fun Exception.isInvalidatedKey() =
        javaClass.simpleName == "KeyPermanentlyInvalidatedException" || this is java.security.UnrecoverableKeyException

    private fun noCredentials() = AppError("no_credentials", "no saved password for this account")

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private val b64 = Base64.getEncoder()
        private val b64d = Base64.getDecoder()

        /** A stable name per account that does not reveal it. */
        fun entryName(enterprise: String, username: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest("$enterprise\u0000$username".toByteArray())
            return "pw_" + d.joinToString("") { "%02x".format(it) }
        }

        /** The app's store: a 256-bit AES key in the Android Keystore (created on first use) and private SharedPreferences. */
        fun android(context: Context, alias: String = "fabriclink-credentials"): CredentialStore {
            val prefs = context.applicationContext.getSharedPreferences("credentials", Context.MODE_PRIVATE)
            val entries = object : SecretEntries {
                override fun get(name: String) = prefs.getString(name, null)
                override fun put(name: String, value: String) = check(prefs.edit().putString(name, value).commit()) { "cannot save" }
                override fun remove(name: String) = check(prefs.edit().remove(name).commit()) { "cannot save" }
            }
            return AesGcmCredentialStore(entries) { keystoreKey(alias) }
        }

        private fun keystoreKey(alias: String): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(alias, null) as? SecretKey)?.let { return it }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return try {
                gen.generateKey()
            } catch (e: GeneralSecurityException) {
                throw AppError("keychain", e.toString())
            }
        }
    }
}
