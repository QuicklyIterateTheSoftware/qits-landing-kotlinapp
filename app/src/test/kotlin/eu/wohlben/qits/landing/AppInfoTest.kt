package eu.wohlben.qits.landing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AppInfoTest {
    @Test
    fun `the public host is the estate's public name`() {
        val info = AppInfo(versionName = "qa", versionCode = 1, domain = "example.org")

        assertEquals("public.qits.example.org", info.publicHost)
    }
}
