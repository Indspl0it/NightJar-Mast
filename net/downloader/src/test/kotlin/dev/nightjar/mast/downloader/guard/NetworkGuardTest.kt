package dev.nightjar.mast.downloader.guard

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.StrictMode
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
class NetworkGuardTest {

    private val applied = ArrayList<StrictMode.VmPolicy>()
    private val direct = Executor { it.run() }

    private fun install(debuggable: Boolean = true, failOnUntagged: Boolean = true): Boolean = NetworkGuard.install(
        debuggable = debuggable,
        failOnUntagged = failOnUntagged,
        currentPolicy = { StrictMode.VmPolicy.LAX },
        applyPolicy = { applied += it },
        executor = direct,
    )

    @After
    fun reset() {
        NetworkGuard.resetForTest()
    }

    @Test
    fun aReleaseBuildInstallsNothing() {
        assertThat(install(debuggable = false)).isFalse()
        assertThat(applied).isEmpty()
        assertThat(NetworkGuard.isInstalled).isFalse()
    }

    @Test
    fun aNotDebuggableAppInstallsNothing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()

        assertThat(NetworkGuard.install(context)).isFalse()
        assertThat(NetworkGuard.isInstalled).isFalse()
    }

    @Test
    fun aDebugBuildSetsThePolicyOnce() {
        assertThat(install()).isTrue()
        assertThat(install()).isTrue()

        assertThat(applied).hasSize(1)
        assertThat(NetworkGuard.isInstalled).isTrue()
    }

    @Test
    fun anUntaggedSocketEndsTheProcessByDefault() {
        install()
        val crashes = ArrayList<Throwable>()
        val cause = RuntimeException("untagged socket")

        NetworkGuard.onUntaggedSocket(cause) { crashes += it }

        assertThat(NetworkGuard.violations).isEqualTo(1)
        val crash = crashes.single()
        assertThat(crash).isInstanceOf(IllegalStateException::class.java)
        assertThat(crash).hasMessageThat().isEqualTo(NetworkGuard.VIOLATION_MESSAGE)
        assertThat(crash).hasCauseThat().isSameInstanceAs(cause)
    }

    @Test
    fun aLogOnlyGuardCountsWithoutEndingTheProcess() {
        install(failOnUntagged = false)
        val crashes = ArrayList<Throwable>()

        NetworkGuard.onUntaggedSocket(RuntimeException("untagged socket")) { crashes += it }
        NetworkGuard.onUntaggedSocket(RuntimeException("untagged socket")) { crashes += it }

        assertThat(NetworkGuard.violations).isEqualTo(2)
        assertThat(crashes).isEmpty()
    }

    @Test
    fun theMessageNamesNoAddressAndNoData() {
        assertThat(NetworkGuard.VIOLATION_MESSAGE).doesNotContainMatch("[0-9]")
    }
}
