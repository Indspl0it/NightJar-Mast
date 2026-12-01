package dev.nightjar.mast.recorder.budget

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeHealthRegistry
import dev.nightjar.mast.core.api.fakes.service.FakePreferenceStore
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PinnedDataHealthTest {
    private val mb = 1_000_000L

    private class TestClock(private val scope: TestScope) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        override fun wallMs(): Long = 1_700_000_000_000L + scope.testScheduler.currentTime
    }

    private class PinnedOnly : RecorderStorage {
        var pinned: Long? = null

        override suspend fun usage(tables: List<String>): StorageUsage = StorageUsage(0L, null)

        override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long = 0L

        override suspend fun pinnedBytes(): Long = pinned ?: throw IOException("not readable")
    }

    @Test
    fun healthWarnsAbovePinnedLimitAndClearsBelowIt() = runTest {
        val storage = PinnedOnly()
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))
        val registry = FakeHealthRegistry()
        backgroundScope.launch { PinnedDataHealth(budget, registry).run() }

        // Not known yet: nothing is reported.
        budget.check()
        runCurrent()
        assertThat(registry.statuses.value).doesNotContainKey(PinnedDataHealth.COMPONENT)

        storage.pinned = 250 * mb
        budget.check()
        runCurrent()
        val over = registry.statuses.value.getValue(PinnedDataHealth.COMPONENT)
        assertThat(over.state).isEqualTo(SourceState.DEGRADED)
        assertThat(over.reasonKey).isEqualTo(PinnedDataHealth.REASON_OVER_LIMIT)

        // A failed read keeps the last report.
        storage.pinned = null
        budget.check()
        runCurrent()
        assertThat(registry.statuses.value.getValue(PinnedDataHealth.COMPONENT).state).isEqualTo(SourceState.DEGRADED)

        storage.pinned = 10 * mb
        budget.check()
        runCurrent()
        assertThat(registry.statuses.value.getValue(PinnedDataHealth.COMPONENT).state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun theHealthOfEachSideOfTheLimit() {
        assertThat(PinnedDataHealth.healthOf(true).state).isEqualTo(SourceState.DEGRADED)
        assertThat(PinnedDataHealth.healthOf(false).state).isEqualTo(SourceState.LIVE)
        assertThat(PinnedDataHealth.healthOf(false).reasonKey).isNull()
    }
}
