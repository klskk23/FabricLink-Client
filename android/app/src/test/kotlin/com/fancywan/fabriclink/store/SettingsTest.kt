package com.fancywan.fabriclink.store

import com.fancywan.fabriclink.api.Node
import com.fancywan.fabriclink.api.Profiles
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    private fun node(id: String, name: String) = Node(id, name, "openvpn", "client\n", "t")
    private fun profiles(vararg n: Node) = Profiles("Acme0001", n.toList(), null)

    @Test
    fun mergeKeepsIdsAndMarksRemovedNodes() {
        var s = Settings().applyProfiles(profiles(node("a", "A"), node("b", "B")), 1)
        assertEquals("a", s.selectedNode)
        s = s.copy(selectedNode = "b")
        // "b" renamed: same id, selection kept.
        s = s.applyProfiles(profiles(node("a", "A"), node("b", "B2")), 2)
        assertEquals("b", s.selectedNode)
        assertEquals("B2", s.nodes[1].name)
        // "a" removed: kept and marked offline, after the live ones.
        s = s.applyProfiles(profiles(node("b", "B2"), node("c", "C")), 3)
        assertEquals(listOf("b" to false, "c" to false, "a" to true), s.nodes.map { it.id to it.offline })
        // A node that comes back is live again.
        s = s.applyProfiles(profiles(node("a", "A")), 4)
        assertFalse(s.nodes.first { it.id == "a" }.offline)
        assertEquals(4L, s.lastRefresh)
    }

    @Test
    fun migrationKeepsPreviousAddress() {
        val s = Settings(server = "https://old.example.com").applyMigration("https://new.example.com")
        assertEquals("https://new.example.com", s.server)
        assertEquals("https://old.example.com", s.previousServer)
        assertEquals(s, s.applyMigration("https://new.example.com"))
    }

    @Test
    fun saveAndReload() {
        val dir = Files.createTempDirectory("fl").toFile()
        val store = SettingsStore(dir.resolve("settings.json"))
        assertEquals(Settings(), store.load())
        val s = Settings(server = "https://api.example.com", enterprise = "Acme0001", username = "alice")
            .applyProfiles(profiles(node("a", "A")), 5)
        store.save(s)
        val back = store.load()
        assertEquals(s, back)
        assertTrue(back.onboarded)
        dir.deleteRecursively()
    }
}
