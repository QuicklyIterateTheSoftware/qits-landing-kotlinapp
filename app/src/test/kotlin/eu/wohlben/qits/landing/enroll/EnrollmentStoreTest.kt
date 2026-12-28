package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class EnrollmentStoreTest {
    @TempDir
    lateinit var dir: File

    private val wrapper = FakeKeyWrapper()
    private val enrollment = Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.tunnel(), Fixtures.PRIVATE_KEY)

    private fun store() = EnrollmentStore(File(dir, "enrollment.json"), wrapper)

    @Test
    fun `an enrollment survives a new store over the same file`() {
        store().save(enrollment)

        val reopened = store()
        assertTrue(reopened.isEnrolled)
        assertEquals(enrollment, reopened.load())
        assertEquals(Fixtures.PEER_ID, reopened.peerId())
        assertEquals(TunnelCredentials(Fixtures.tunnel(), Fixtures.PRIVATE_KEY), reopened.current())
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
        assertFalse(store.updateTunnel(Fixtures.tunnel()))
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

        assertTrue(store.updateTunnel(Fixtures.tunnel(publicAddress = "203.0.113.7")))
        assertEquals(Fixtures.tunnel(publicAddress = "203.0.113.7"), store().load()!!.tunnelJson)
        assertEquals(Fixtures.PRIVATE_KEY, store().load()!!.privateKey)
        assertEquals(1, wrapper.seals, "a refresh never seals the key again")
    }

    @Test
    fun `the same tunnel in another key order is no change`() {
        val store = store()
        store.save(enrollment)
        val reordered = """{"edge":${Fixtures.EDGE},"tunnelIp":"100.96.0.10","peerId":"${Fixtures.PEER_ID}"}"""

        assertFalse(store.updateTunnel(reordered))
        assertEquals(Fixtures.tunnel(), store.load()!!.tunnelJson)
    }

    /** What the app before qits-5348 reads of `enrollment.json`. Frozen: never adapt it to the app of today. */
    @Serializable
    private data class StoredBefore(val version: Int = 1, val peerId: String, val name: String, val tunnelJson: String, val iv: String, val ciphertext: String)

    private fun readByTheAppBefore(): StoredBefore =
        Json { ignoreUnknownKeys = true }.decodeFromString(File(dir, "enrollment.json").readText())

    @Test
    fun `the way through the nodes stands beside the old one, which the app before still finds`() {
        val store = store()
        store.save(enrollment)
        val before = File(dir, "enrollment.json").readText()
        assertNull(store.nodesWay())

        store.changeNodesWay(Fixtures.PEER_ID) { it.copy(tunnelJson = Fixtures.nodesTunnel()) }
        assertEquals(Fixtures.tunnel(), store().current()!!.tunnelJson, "stored is not in use")

        store.changeNodesWay(Fixtures.PEER_ID) { it.copy(inUse = true) }
        assertEquals(TunnelCredentials(Fixtures.nodesTunnel(), Fixtures.PRIVATE_KEY), store().current())
        assertEquals(Fixtures.tunnel(), store().oldTunnel())
        assertEquals(before, File(dir, "enrollment.json").readText(), "not a byte of it changed")
        assertEquals(Fixtures.tunnel(), readByTheAppBefore().tunnelJson)

        store.clear()
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `a leftover or unreadable file of the nodes leaves the enrollment alone`() {
        val store = store()
        store.save(enrollment)
        store.changeNodesWay(Fixtures.PEER_ID) { it.copy(tunnelJson = Fixtures.nodesTunnel(), inUse = true) }
        val nodes = File(dir, "nodes.json")
        val ofAnother = nodes.readText().replaceFirst(Fixtures.PEER_ID, "00000000-0000-4000-8000-000000000002")

        for (text in listOf(ofAnother, "{not json", "")) {
            nodes.writeText(text)
            File(dir, "nodes-copy.json").writeText(text)
            assertNull(store().nodesWay(), text)
            assertEquals(Fixtures.tunnel(), store().current()!!.tunnelJson)
        }
        store.changeNodesWay("00000000-0000-4000-8000-000000000002") { it.copy(inUse = true) }
        assertEquals("", nodes.readText(), "another enrollment's change is none")
    }

    @Test
    fun `a phone that joined the nodes has no old way, and the app before keeps its enrollment`() {
        val joined = enrollment.copy(tunnelJson = Fixtures.nodesTunnel(), nodesOnly = true)
        store().save(joined)

        assertEquals(joined, store().load())
        assertEquals(Fixtures.nodesTunnel(), store().current()!!.tunnelJson)
        assertNull(store().oldTunnel())
        assertFalse(store().updateTunnel(Fixtures.tunnel()))
        // It has no tunnel the old app can start: with one it would ask network-access, and give the phone up.
        val before = readByTheAppBefore()
        assertEquals(Fixtures.PEER_ID, before.peerId)
        assertFalse("edge" in before.tunnelJson)
    }

    @Test
    fun `a nodes file that a crash left empty is read from its copy`() {
        for (joined in listOf(false, true)) {
            val store = store()
            store.save(if (joined) enrollment.copy(tunnelJson = Fixtures.nodesTunnel(), nodesOnly = true) else enrollment)
            store.changeNodesWay(Fixtures.PEER_ID) { it.copy(tunnelJson = Fixtures.nodesTunnel(), inUse = true) }
            val copy = File(dir, "nodes-copy.json")
            val written = copy.readText()
            store.changeNodesWay(Fixtures.PEER_ID) { it.copy(silentSince = 5) }
            assertEquals(written, copy.readText(), "a silence does not touch the copy")

            for (text in listOf("", "{not json")) {
                File(dir, "nodes.json").writeText(text)
                assertEquals(Fixtures.nodesTunnel(), store().current()!!.tunnelJson)
            }
            File(dir, "nodes.json").delete()
            assertTrue(store().nodesWay()!!.inUse)
        }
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
        store.changeNodesWay(Fixtures.PEER_ID) { it.copy(inUse = true) }
        SessionStore(File(dir, "session.json"), wrapper, files).save("refresh-1")

        assertEquals(listOf("enrollment.json.tmp", "nodes.json.tmp", "nodes-copy.json.tmp", "session.json.tmp"), synced)
    }

    @Test
    fun `a change that finds the disk full counts, and is written later`() {
        var full = false
        val store = EnrollmentStore(File(dir, "enrollment.json"), wrapper, SafeFiles { if (full) throw IOException("No space left on device") })
        store.save(enrollment)
        full = true

        assertFalse(store.changeNodesWay(Fixtures.PEER_ID) { it.copy(tunnelJson = Fixtures.nodesTunnel(), inUse = true) })
        assertEquals(Fixtures.nodesTunnel(), store.current()!!.tunnelJson)
        assertEquals(listOf("enrollment.json"), dir.list()!!.toList())

        full = false
        assertTrue(store.changeNodesWay(Fixtures.PEER_ID) { it })
        assertEquals(Fixtures.nodesTunnel(), store().current()!!.tunnelJson)
    }

    @Test
    fun `clear forgets the enrollment`() {
        val store = store()
        store.save(enrollment)
        store.clear()

        assertFalse(store.isEnrolled)
        assertNull(store.load())
    }
}
