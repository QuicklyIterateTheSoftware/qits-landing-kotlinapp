package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class EnrollmentStoreTest {
    @TempDir
    lateinit var dir: File

    private val wrapper = FakeKeyWrapper()
    private val enrollment = Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.nodesTunnel(), Fixtures.PRIVATE_KEY)

    private fun store() = EnrollmentStore(File(dir, "enrollment.json"), wrapper)

    @Test
    fun `an enrollment survives a new store over the same file`() {
        store().save(enrollment)

        val reopened = store()
        assertTrue(reopened.isEnrolled)
        assertEquals(enrollment, reopened.load())
        assertEquals(Fixtures.PEER_ID, reopened.peerId())
        assertEquals(Fixtures.nodesTunnel(), reopened.tunnelJson())
        assertEquals(TunnelCredentials(Fixtures.nodesTunnel(), Fixtures.PRIVATE_KEY), reopened.current())
    }

    @Test
    fun `the private key is on disk only sealed`() {
        store().save(enrollment)

        val text = File(dir, "enrollment.json").readText()
        assertFalse(text.contains(Fixtures.PRIVATE_KEY))
        assertTrue(text.contains(Fixtures.PEER_ID))
        assertTrue(text.contains("\"iv\""))
        assertTrue(text.contains("\"ciphertext\""))
        assertEquals(1, wrapper.seals)
        assertFalse(enrollment.toString().contains(Fixtures.PRIVATE_KEY))
        assertFalse(File(dir, "enrollment.json.tmp").exists())
    }

    @Test
    fun `nothing stored is not enrolled`() {
        val store = store()
        assertFalse(store.isEnrolled)
        assertNull(store.load())
        assertNull(store.current())
        assertFalse(store.updateTunnel(Fixtures.nodesTunnel()))
    }

    @Test
    fun `a key the wrapper cannot open means enrolling again`() {
        store().save(enrollment)
        wrapper.key = FakeKeyWrapper.newKey()

        assertNull(store().load())
        assertNull(store().current())
    }

    @Test
    fun `a corrupt file means enrolling again`() {
        File(dir, "enrollment.json").writeText("{not json")

        assertNull(store().load())
        assertNull(store().peerId())
    }

    @Test
    fun `a refreshed tunnel replaces the stored one and keeps the key`() {
        val store = store()
        store.save(enrollment)

        assertTrue(store.updateTunnel(Fixtures.nodesTunnel(node = "other")))
        assertEquals(Fixtures.nodesTunnel(node = "other"), store().load()!!.tunnelJson)
        assertEquals(Fixtures.PRIVATE_KEY, store().load()!!.privateKey)
        assertEquals(1, wrapper.seals, "a refresh never seals the key again")
    }

    @Test
    fun `the same tunnel in another key order is no change`() {
        val store = store()
        store.save(enrollment)

        assertFalse(store.updateTunnel(Fixtures.nodesTunnelReordered()))
        assertEquals(Fixtures.nodesTunnel(), store.load()!!.tunnelJson)
    }

    @Test
    fun `legacy nodes files from the dual-network transition are read and consolidated on update`() {
        // Simulates a phone that moved via NodesMove or joined nodes on a previous release:
        // enrollment.json holds a placeholder/old tunnel, while nodes.json holds the active nodes tunnel.
        val placeholder = """{"network":"nodes"}"""
        store().save(enrollment.copy(tunnelJson = placeholder))
        val legacyTunnel = Fixtures.nodesTunnel().replace("\n", "")
        val escaped = legacyTunnel.replace("\\", "\\\\").replace("\"", "\\\"")
        val legacyNodes = """{"peerId":"${Fixtures.PEER_ID}","tunnelJson":"$escaped","inUse":true,"asked":true}"""
        File(dir, "nodes.json").writeText(legacyNodes)
        File(dir, "nodes-copy.json").writeText(legacyNodes)

        assertEquals(legacyTunnel, store().load()!!.tunnelJson)
        assertEquals(legacyTunnel, store().tunnelJson())
        assertFalse(store().updateTunnel(Fixtures.nodesTunnelReordered()))

        // Falls back to nodes-copy.json if nodes.json is corrupt or empty.
        File(dir, "nodes.json").writeText("{corrupt")
        assertEquals(legacyTunnel, store().load()!!.tunnelJson)

        // An update writes the new tunnel directly into enrollment.json and removes legacy files.
        assertTrue(store().updateTunnel(Fixtures.nodesTunnel(node = "other")))
        assertFalse(File(dir, "nodes.json").exists())
        assertFalse(File(dir, "nodes-copy.json").exists())
        assertEquals(Fixtures.nodesTunnel(node = "other"), store().load()!!.tunnelJson)
    }

    @Test
    fun `each file is on the disk before it takes the place of the old one`() {
        val synced = mutableListOf<String>()
        val files = SafeFiles { out ->
            out.fd.sync()
            val temp = dir.listFiles()!!.single { it.name.endsWith(".tmp") }
            assertTrue(temp.readText().endsWith("}"), "whole before the sync")
            synced += temp.name
        }
        val store = EnrollmentStore(File(dir, "enrollment.json"), wrapper, files)
        store.save(enrollment)
        SessionStore(File(dir, "session.json"), wrapper, files).save("refresh-1")

        assertEquals(listOf("enrollment.json.tmp", "session.json.tmp"), synced)
    }

    @Test
    fun `clear forgets the enrollment and any legacy nodes files`() {
        val store = store()
        store.save(enrollment)
        File(dir, "nodes.json").writeText("{}")
        File(dir, "nodes-copy.json").writeText("{}")
        store.clear()

        assertFalse(store.isEnrolled)
        assertNull(store.load())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }
}
