package eu.wohlben.qits.landing

import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import eu.wohlben.qits.landing.enroll.AndroidKeystoreWrapper
import eu.wohlben.qits.landing.enroll.Enrollment
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore

/** What only a device can show (JUnit 4, as AndroidJUnitRunner runs it): the JVM tests use fakes. */
class OnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    /** The whole object graph is built, the tunnel core's native library with it, and the home screen opens. */
    @Test
    fun theAppStarts() {
        val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        instrumentation.waitForIdleSync()
        assertTrue(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        instrumentation.runOnMainSync { activity.finish() }
    }

    /** The enrollment's private key is sealed by the real Android Keystore, and only its key opens it. */
    @Test
    fun theKeystoreSealsTheEnrollment() {
        val alias = "qits-test-wrap"
        val file = File(app.cacheDir, "on-device-test.json").apply { delete() }
        val enrollment = Enrollment("peer", "phone", "{}", "not-a-real-key")
        try {
            EnrollmentStore(file, AndroidKeystoreWrapper(alias)).save(enrollment)
            assertFalse(file.readText().contains(enrollment.privateKey))
            assertEquals(enrollment, EnrollmentStore(file, AndroidKeystoreWrapper(alias)).load())
            deleteKey(alias)
            assertNull(EnrollmentStore(file, AndroidKeystoreWrapper(alias)).load())
        } finally {
            deleteKey(alias)
            file.delete()
        }
    }

    private fun deleteKey(alias: String) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
}
