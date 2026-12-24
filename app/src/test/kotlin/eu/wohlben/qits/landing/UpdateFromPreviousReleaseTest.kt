package eu.wohlben.qits.landing

import android.content.SharedPreferences
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import eu.wohlben.qits.landing.enroll.KeyWrapper
import eu.wohlben.qits.landing.enroll.Sealed
import eu.wohlben.qits.landing.panes.StoredPaneChoices
import eu.wohlben.qits.landing.work.WorkFilter
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy

/**
 * The update test from the previous release. The files under `previous-release/<version>/` are
 * what the releases 2026.1220.160202 (enrollment.json only) and 2026.1220.204535 (enrollment.json
 * and session.json) left in `noBackupFilesDir` on the phone. An in-place update keeps that
 * directory and the Keystore aliases `qits-enrollment-wrap` and `qits-session-wrap`, so the new
 * build must read them unchanged. They are frozen: never regenerate them from the current code,
 * or the test would only prove that today's code reads what today's code writes.
 *
 * The values are sealed by [FixedKeyWrapper], which stands in for the Keystore.
 */
class UpdateFromPreviousReleaseTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private val wrapper = FixedKeyWrapper()

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    /** Opens what the sealed values of the fixtures were made with: XOR with a fixed byte, a fixed IV. */
    private class FixedKeyWrapper : KeyWrapper {
        override fun seal(plain: ByteArray) = Sealed(IV, plain.map { (it.toInt() xor KEY).toByte() }.toByteArray())

        override fun open(sealed: Sealed): ByteArray {
            check(sealed.iv.contentEquals(IV)) { "not sealed by this key" }
            return sealed.ciphertext.map { (it.toInt() xor KEY).toByte() }.toByteArray()
        }

        private companion object {
            const val KEY = 0x5A
            val IV = ByteArray(12) { it.toByte() }
        }
    }

    private fun installed(release: String) {
        val source = File(javaClass.getResource("/previous-release/$release")!!.toURI())
        source.copyRecursively(dir)
    }

    private fun enrollment() = EnrollmentStore(File(dir, "enrollment.json"), wrapper)

    private fun session() = AuthSession(
        tokens = TokenClient(OkHttpClient(), server.url("/idp/token")),
        store = SessionStore(File(dir, "session.json"), wrapper),
    )

    @Test
    fun `from the release that only enrolled, the enrollment loads and the first sign-in is still to come`() {
        installed("2026.1220.160202")

        val enrollment = enrollment().load()
        val session = session().also { it.restore() }

        assertNotNull(enrollment)
        assertEquals("00000000-0000-4000-8000-000000000001", enrollment!!.peerId)
        assertEquals("pixel-8", enrollment.name)
        assertEquals("cHJpdmF0ZS1rZXktZm9yLXRlc3RzLW9ubHktMzJieXQ=", enrollment.privateKey)
        assertEquals(SessionState.SignedOut(expired = false), session.state.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `from the release that also signed in, the session continues with the stored refresh token`() {
        installed("2026.1220.204535")
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(
                """{"access_token":"access-2","token_type":"Bearer","expires_in":900,"refresh_token":"refresh-2","refresh_expires_in":2592000}""",
            ).build(),
        )

        val enrollment = enrollment().load()
        val session = session().also { it.restore() }

        assertEquals("00000000-0000-4000-8000-000000000001", enrollment!!.peerId)
        assertEquals("pixel-8", enrollment.name)
        assertEquals(SessionState.SignedIn, session.state.value)
        assertEquals("access-2", session.accessToken())
        assertEquals(
            "grant_type=refresh_token&client_id=qits-android&refresh_token=refresh-from-previous-release",
            server.takeRequest().body!!.utf8(),
        )
    }

    @Test
    fun `from the release that remembered the choices, the project and the filter stay chosen`() {
        // What release 2026.1224 and before wrote to the preferences `panes`: the project's slug, never its id.
        val stored = mapOf("project" to "other", "work-filter" to "READY")
        val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            check(method.name == "getString") { "only read: ${method.name}" }
            stored[args[0]] ?: args[1]
        } as SharedPreferences

        val choices = StoredPaneChoices(preferences)

        assertEquals("other", choices.slug)
        assertEquals(WorkFilter.READY, choices.workFilter)
    }
}
