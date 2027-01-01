package eu.wohlben.qits.landing.update

import eu.wohlben.qits.integrations.android.update.KnownVersion
import eu.wohlben.qits.integrations.android.update.UpdatedInfo
import eu.wohlben.qits.integrations.android.update.UpdatedNotice
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UpdatedNoticeTest {
    private class FakeKnownVersion(
        override var versionCode: Int?,
        override var versionName: String? = null,
    ) : KnownVersion

    /** A process start of version [code] / [name]. */
    private fun start(known: KnownVersion, code: Int, name: String = "v$code") =
        UpdatedNotice(known, code, name)

    @Test
    fun `a higher versionCode than the known one is announced with previousVersion`() {
        val notice = start(FakeKnownVersion(1, "2026.1231.212113"), 2, "2027.101.1532")

        assertEquals(UpdatedInfo("2027.101.1532", "2026.1231.212113"), notice.notice.value)
        assertEquals("2027.101.1532", notice.version.value)
    }

    @Test
    fun `the same versionCode says nothing`() {
        val known = FakeKnownVersion(2, "v2")
        val notice = start(known, 2, "v2")

        assertNull(notice.notice.value)
        assertNull(notice.version.value)
        assertEquals("v2", known.versionName)
    }

    @Test
    fun `normal start backfills versionName on legacy installs that only stored versionCode`() {
        val known = FakeKnownVersion(versionCode = 1, versionName = null)
        val normalStart = start(known, 1, "2026.1231.212113")

        assertNull(normalStart.notice.value)
        assertEquals("2026.1231.212113", known.versionName)

        val afterUpgrade = start(known, 2, "2027.101.1532")
        assertEquals(UpdatedInfo("2027.101.1532", "2026.1231.212113"), afterUpgrade.notice.value)
    }

    @Test
    fun `upgrading directly from legacy prefs without versionName exposes null previousVersion`() {
        val known = FakeKnownVersion(versionCode = 1, versionName = null)
        val notice = start(known, 2, "2027.101.1532")

        assertEquals(UpdatedInfo("2027.101.1532", null), notice.notice.value)
        assertEquals(1, known.versionCode)
        assertNull(known.versionName)

        notice.dismiss()
        assertEquals(2, known.versionCode)
        assertEquals("2027.101.1532", known.versionName)
    }

    @Test
    fun `with none stored it says nothing, persists both fields, and announces the next update`() {
        val known = FakeKnownVersion(null, null)
        assertNull(start(known, 1, "2026.1231.212113").notice.value)
        assertEquals(1, known.versionCode)
        assertEquals("2026.1231.212113", known.versionName)

        assertEquals(
            UpdatedInfo("2027.101.1532", "2026.1231.212113"),
            start(known, 2, "2027.101.1532").notice.value,
        )
    }

    @Test
    fun `it stays over further starts until it is dismissed`() {
        val known = FakeKnownVersion(1, "v1")
        // The background start that only delivers the install's result.
        start(known, 2, "v2")
        assertEquals(UpdatedInfo("v2", "v1"), start(known, 2, "v2").notice.value)
        assertEquals(UpdatedInfo("v2", "v1"), start(known, 2, "v2").notice.value)
    }

    @Test
    fun `dismissed it is gone, updates both fields, and announces the next update`() {
        val known = FakeKnownVersion(1, "v1")
        val notice = start(known, 2, "v2")
        notice.dismiss()

        assertNull(notice.notice.value)
        assertNull(notice.version.value)
        assertEquals(2, known.versionCode)
        assertEquals("v2", known.versionName)
        assertNull(start(known, 2, "v2").notice.value)
        assertEquals(UpdatedInfo("v3", "v2"), start(known, 3, "v3").notice.value)
    }

    @Test
    fun `an unread multi-hop update preserves the original previousVersion`() {
        val known = FakeKnownVersion(1, "2026.1231.212113")
        start(known, 2, "2027.101.905")
        val third = start(known, 3, "2027.101.1532")

        assertEquals(UpdatedInfo("2027.101.1532", "2026.1231.212113"), third.notice.value)
    }

    @Test
    fun `a downgrade says nothing, resets both fields, and the next update counts from it`() {
        val known = FakeKnownVersion(3, "v3")
        assertNull(start(known, 1, "v1").notice.value)
        assertEquals(1, known.versionCode)
        assertEquals("v1", known.versionName)
        assertEquals(UpdatedInfo("v2", "v1"), start(known, 2, "v2").notice.value)
    }
}
