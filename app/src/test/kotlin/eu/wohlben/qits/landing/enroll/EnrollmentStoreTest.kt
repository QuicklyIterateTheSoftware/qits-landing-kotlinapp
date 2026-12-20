package eu.wohlben.qits.landing.enroll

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

    @Test
    fun `clear forgets the enrollment`() {
        val store = store()
        store.save(enrollment)
        store.clear()

        assertFalse(store.isEnrolled)
        assertNull(store.load())
    }
}
