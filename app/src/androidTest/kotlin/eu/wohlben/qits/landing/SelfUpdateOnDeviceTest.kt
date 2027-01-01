package eu.wohlben.qits.landing

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import eu.wohlben.qits.integrations.android.update.SystemApkInstaller
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The app replaces itself through the real installer (qits-5070). A success kills this process, so
 * only the release step `self-update test` (.config/qits/release-steps.yml) can judge it: it names
 * the newer APK in the argument `selfUpdateApk` and then reads the installed versionCode. Without
 * the argument, as in `connectedDebugAndroidTest`, the test skips itself.
 */
class SelfUpdateOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    @Test
    fun theAppReplacesItself() {
        val path = InstrumentationRegistry.getArguments().getString("selfUpdateApk")
        assumeTrue("only the release step `self-update test` names an APK", path != null)
        val apk = File(path!!)
        assertTrue("the app cannot read $apk", apk.canRead())
        val installer = SystemApkInstaller(app)
        assertTrue("the app may not install apps", installer.canInstall())

        // In front, as when a person says yes to the update.
        instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        installer.install(apk)

        Thread.sleep(WAIT)
        fail("the app was not replaced within $WAIT ms: the system most likely asked for a confirmation")
    }

    private companion object {
        /** Longer than the step waits for the update (120 s), shorter than it lets this run (180 s). */
        const val WAIT = 150_000L
    }
}
