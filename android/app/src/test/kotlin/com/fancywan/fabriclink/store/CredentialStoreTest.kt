package com.fancywan.fabriclink.store

import com.fancywan.fabriclink.api.AppError
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CredentialStoreTest {
    private class MapEntries : SecretEntries {
        val map = mutableMapOf<String, String>()
        override fun get(name: String) = map[name]
        override fun put(name: String, value: String) { map[name] = value }
        override fun remove(name: String) { map.remove(name) }
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun expectNoCredentials(fn: () -> Unit) {
        try {
            fn()
            fail("expected no_credentials")
        } catch (e: AppError) {
            assertEquals("no_credentials", e.code)
        }
    }

    @Test fun savesEncryptedPerAccount() {
        val entries = MapEntries()
        var key = newKey()
        val store = AesGcmCredentialStore(entries) { key }
        store.save("Acme0001", "alice", "s3cret-pass")
        store.save("Acme0001", "bob", "other")
        assertEquals("s3cret-pass", store.load("Acme0001", "alice"))
        assertEquals("other", store.load("Acme0001", "bob"))
        expectNoCredentials { store.load("Acme0002", "alice") }
        // Neither the password nor the account appear in storage; the IV is fresh each time.
        val stored = entries.map.entries.joinToString()
        assertFalse(stored.contains("s3cret") || stored.contains("alice") || stored.contains("Acme"))
        val first = entries.map.getValue(AesGcmCredentialStore.entryName("Acme0001", "alice"))
        store.save("Acme0001", "alice", "s3cret-pass")
        assertNotEquals(first, entries.map.getValue(AesGcmCredentialStore.entryName("Acme0001", "alice")))
        store.delete("Acme0001", "bob")
        expectNoCredentials { store.load("Acme0001", "bob") }
        // A swapped entry (other account's ciphertext) fails authentication.
        entries.map[AesGcmCredentialStore.entryName("Acme0001", "bob")] = entries.map.getValue(AesGcmCredentialStore.entryName("Acme0001", "alice"))
        expectNoCredentials { store.load("Acme0001", "bob") }
        // A new key (e.g. the Keystore was reset): the password must be entered again.
        key = newKey()
        expectNoCredentials { store.load("Acme0001", "alice") }
        assertTrue(entries.map.isEmpty())
    }

    @Test fun keystoreFailuresAreReported() {
        val store = AesGcmCredentialStore(MapEntries()) { throw java.security.KeyStoreException("keystore unavailable") }
        try {
            store.save("Acme0001", "alice", "pw")
            fail()
        } catch (e: AppError) {
            assertEquals("keychain", e.code)
        }
    }
}
