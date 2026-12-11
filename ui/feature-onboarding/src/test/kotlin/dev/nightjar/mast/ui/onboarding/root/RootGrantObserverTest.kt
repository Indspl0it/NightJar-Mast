package dev.nightjar.mast.ui.onboarding.root

import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The recorder start request on a root grant: timing, once per grant, retries and missing inputs. */
@OptIn(ExperimentalCoroutinesApi::class)
class RootGrantObserverTest {

    private val probe = MutableSharedFlow<ProbeSnapshot>(replay = 1)
    private val source = object : DeviceCheckSource {
        override val probe: Flow<ProbeSnapshot> = this@RootGrantObserverTest.probe
        override suspend fun rerun() = Unit
        override suspend fun requestRoot() = Unit
    }

    /** Records the virtual time of each start request. It fails the first [failures] requests. */
    private inner class FakeStarter(private val scope: TestScope, var failures: Int = 0) : RecorderStartRequest {
        val calls = mutableListOf<Long>()

        override suspend fun requestStart() {
            calls += scope.testScheduler.currentTime
            if (failures > 0) {
                failures--
                error("start failed")
            }
        }
    }

    @Test
    fun `a grant sends the start request within 1 s and before Continue`() = runTest {
        val starter = FakeStarter(this)
        val observer = RootGrantObserver(source, starter, backgroundScope)
        assertTrue(observer.start())
        probe.emit(ProbeSnapshot.Running)
        probe.emit(done(RootState.NOT_GRANTED))
        runCurrent()
        assertEquals(emptyList(), starter.calls)
        advanceTimeBy(5_000)
        val grantedAt = testScheduler.currentTime
        probe.emit(done(RootState.GRANTED))
        advanceTimeBy(1_000)
        assertEquals(1, starter.calls.size)
        assertTrue(starter.calls.single() - grantedAt <= 1_000)
    }

    @Test
    fun `the same grant seen again sends no new request, a new grant after a revoke does`() = runTest {
        val starter = FakeStarter(this)
        val observer = RootGrantObserver(source, starter, backgroundScope)
        observer.start()
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        probe.emit(ProbeSnapshot.Running) // "Try again" runs the probe again.
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        assertEquals(1, starter.calls.size)
        probe.emit(done(RootState.DENIED))
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        assertEquals(2, starter.calls.size)
    }

    @Test
    fun `a grant found at start counts, for example after a restart mid-onboarding`() = runTest {
        probe.emit(done(RootState.GRANTED))
        val starter = FakeStarter(this)
        RootGrantObserver(source, starter, backgroundScope).start()
        runCurrent()
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `a failed request waits for the next grant report and no timer sends it again`() = runTest {
        val starter = FakeStarter(this, failures = 1)
        val observer = RootGrantObserver(source, starter, backgroundScope)
        observer.start()
        probe.emit(done(RootState.GRANTED))
        advanceTimeBy(3_600_000)
        assertEquals(1, starter.calls.size)
        assertEquals(1L, observer.failureCount)

        // "Try again" runs the probe again and it reports the same grant: the owed request goes out.
        probe.emit(ProbeSnapshot.Running)
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        assertEquals(2, starter.calls.size)

        // It worked, so one more report of the same grant sends nothing.
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        assertEquals(2, starter.calls.size)
    }

    @Test
    fun `a revoke ends the owed request`() = runTest {
        val starter = FakeStarter(this, failures = 5)
        RootGrantObserver(source, starter, backgroundScope).start()
        probe.emit(done(RootState.GRANTED))
        runCurrent()
        probe.emit(done(RootState.DENIED))
        probe.emit(done(RootState.DENIED))
        advanceTimeBy(10_000)
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `a probe that is running or failed changes nothing`() = runTest {
        val starter = FakeStarter(this)
        RootGrantObserver(source, starter, backgroundScope).start()
        probe.emit(ProbeSnapshot.Running)
        probe.emit(ProbeSnapshot.Failed("no answer"))
        advanceTimeBy(5_000)
        assertEquals(emptyList(), starter.calls)
    }

    @Test
    fun `a failing probe flow ends the watch without a crash`() = runTest {
        val failing = object : DeviceCheckSource {
            override val probe: Flow<ProbeSnapshot> = flow { error("probe broke") }
            override suspend fun rerun() = Unit
            override suspend fun requestRoot() = Unit
        }
        val observer = RootGrantObserver(failing, FakeStarter(this), backgroundScope)
        observer.start()
        runCurrent()
        assertEquals(1L, observer.failureCount)
    }

    @Test
    fun `start works once, and without a probe source or a start binding it does nothing`() = runTest {
        val observer = RootGrantObserver(source, FakeStarter(this), backgroundScope)
        assertTrue(observer.start())
        assertFalse(observer.start())
        observer.stop()
        assertTrue(observer.start())
        assertFalse(RootGrantObserver(null, FakeStarter(this), backgroundScope).start())
        assertFalse(RootGrantObserver(source, null, backgroundScope).start())
    }

    private fun done(root: RootState) = ProbeSnapshot.Done(
        ProbeResult(
            tier = Tier.T1,
            root = root,
            modemData = CapabilityCheck(available = root == RootState.GRANTED),
            radioControl = CapabilityCheck(available = false),
            bootModuleInstalled = null,
            lsposedActive = null,
        ),
    )
}
