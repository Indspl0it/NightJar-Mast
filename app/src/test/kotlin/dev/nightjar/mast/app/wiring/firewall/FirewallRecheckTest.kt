package dev.nightjar.mast.app.wiring.firewall

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FirewallRecheckTest {
    @Test
    fun `each app start gives one check and no other check ever runs`() = runTest(UnconfinedTestDispatcher()) {
        val starts = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var checks = 0
        FirewallRecheck(starts) {
            checks += 1
            ModuleReply.Unavailable("no_root")
        }.start(backgroundScope)

        assertThat(checks).isEqualTo(0)
        starts.emit(Unit)
        assertThat(checks).isEqualTo(1)
        // A failed check is not tried again: time passes and nothing runs.
        testScheduler.advanceTimeBy(24L * 60L * 60L * 1000L)
        testScheduler.runCurrent()
        assertThat(checks).isEqualTo(1)
        starts.emit(Unit)
        assertThat(checks).isEqualTo(2)
    }

    @Test
    fun `a check that throws is logged and the next app start still checks`() = runTest(UnconfinedTestDispatcher()) {
        val starts = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var checks = 0
        FirewallRecheck(starts) {
            checks += 1
            if (checks == 1) throw IllegalStateException("boom")
            ModuleReply.Unavailable("module_absent")
        }.start(backgroundScope)

        starts.emit(Unit)
        starts.emit(Unit)

        assertThat(checks).isEqualTo(2)
    }

    @Test
    fun `one start value gives exactly one check`() = runTest(UnconfinedTestDispatcher()) {
        var checks = 0
        FirewallRecheck(flowOf(Unit)) {
            checks += 1
            ModuleReply.Unavailable("module_absent")
        }.start(backgroundScope)

        assertThat(checks).isEqualTo(1)
    }
}
