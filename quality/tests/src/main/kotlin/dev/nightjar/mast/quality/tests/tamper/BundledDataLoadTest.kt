package dev.nightjar.mast.quality.tests.tamper

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The device profiles and F3 maps of the installed app load without a problem.
 *
 * The test opens the installed app APK read-only (its path comes from `pm path` as the shell UID)
 * and runs the real device profile loader and linter over the real bundled files. The load must
 * accept at least one profile, and it must reject no file. A file that the loader rejects shows
 * here before it shows as a missing profile on a phone.
 *
 * The test reads only. It writes nothing on the device, so it may run on any phone with the app.
 */
@RunWith(AndroidJUnit4::class)
class BundledDataLoadTest {

    private lateinit var apk: ApkAssetSource

    @Before
    fun openApk() {
        apk = ApkAssetSource.openApp()
    }

    @After
    fun closeApk() {
        if (::apk.isInitialized) apk.close()
    }

    @Test
    fun everyBundledProfileAndMapLoads() {
        val report = DeviceProfileLoader(apk, ProfileLinter()).load()
        assertTrue("The app has no accepted profile: ${report.problems}", report.accepted.isNotEmpty())
        assertTrue("The loader rejected bundled files: ${report.problems}", report.rejected.isEmpty())
    }
}
