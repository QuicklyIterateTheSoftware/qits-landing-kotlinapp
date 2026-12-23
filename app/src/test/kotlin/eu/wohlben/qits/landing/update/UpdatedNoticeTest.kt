package eu.wohlben.qits.landing.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UpdatedNoticeTest {
    private class FakeKnownVersion(override var versionCode: Int?) : KnownVersion

    /** A process start of version [code]. */
    private fun start(known: KnownVersion, code: Int) = UpdatedNotice(known, code, "v$code")

    @Test
    fun `a higher versionCode than the known one is announced`() {
        assertEquals("v2", start(FakeKnownVersion(1), 2).version.value)
    }

    @Test
    fun `the same versionCode says nothing`() {
        assertNull(start(FakeKnownVersion(2), 2).version.value)
    }

    @Test
    fun `with none stored it says nothing, and announces the next update`() {
        val known = FakeKnownVersion(null)
        assertNull(start(known, 1).version.value)
        assertEquals("v2", start(known, 2).version.value)
    }

    @Test
    fun `it stays over further starts until it is dismissed`() {
        val known = FakeKnownVersion(1)
        // The background start that only delivers the install's result.
        start(known, 2)
        assertEquals("v2", start(known, 2).version.value)
        assertEquals("v2", start(known, 2).version.value)
    }

    @Test
    fun `dismissed it is gone, on later starts too, until the next update`() {
        val known = FakeKnownVersion(1)
        val notice = start(known, 2)
        notice.dismiss()
        assertNull(notice.version.value)
        assertNull(start(known, 2).version.value)
        assertEquals("v3", start(known, 3).version.value)
    }

    @Test
    fun `an update over an unread notice announces the newest version`() {
        val known = FakeKnownVersion(1)
        start(known, 2)
        assertEquals("v3", start(known, 3).version.value)
    }

    @Test
    fun `a downgrade says nothing, and the next update counts from it`() {
        val known = FakeKnownVersion(3)
        assertNull(start(known, 1).version.value)
        assertEquals("v2", start(known, 2).version.value)
    }
}
