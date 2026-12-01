package dev.nightjar.mast.recorder.budget

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakePreferenceStore
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.days

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderBudgetTest {
    private val mb = 1_000_000L

    private class TestClock(private val scope: TestScope) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        override fun wallMs(): Long = 1_700_000_000_000L + scope.testScheduler.currentTime
    }

    /** Usage per category, keyed by the first table. Deletes lower the usage by what they free. */
    private class FakeStorage : RecorderStorage {
        val bytes = mutableMapOf<String, Long>()
        val oldest = mutableMapOf<String, Long?>()
        val deletes = mutableListOf<Pair<List<String>, Long>>()
        var usageReads = 0
        var failUsage = false

        /** A write to the tables of a category: emit its tables. */
        val written = MutableSharedFlow<List<String>>(extraBufferCapacity = 8)

        // Like the real source: one item once the observer is registered, then one per write.
        override fun changes(tables: List<String>): Flow<Unit> = written.filter { it == tables }.map { }.onStart { emit(Unit) }

        override suspend fun usage(tables: List<String>): StorageUsage {
            if (failUsage) throw IOException("database locked")
            usageReads++
            return StorageUsage(bytes[tables.first()] ?: 0L, oldest[tables.first()])
        }

        override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long {
            deletes += tables to bytesToFree
            bytes[tables.first()] = (bytes[tables.first()] ?: 0L) - bytesToFree
            return bytesToFree
        }

        var pinned: Long? = 0L

        override suspend fun pinnedBytes(): Long = pinned ?: throw IOException("pinned size not readable")
    }

    @Test
    fun aCategoryOverItsCapIsTrimmedToNinetyPercent() = runTest {
        val storage = FakeStorage().apply {
            bytes["events"] = 350 * mb
            bytes["cell_samples"] = 100 * mb
        }
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        budget.check()

        assertThat(storage.deletes).containsExactly(listOf("events") to (350 - 270) * mb)
        assertThat(storage.bytes["events"]).isEqualTo(270 * mb)
        assertThat(budget.freed).isEqualTo(80 * mb)
    }

    @Test
    fun theCheckRunsAtStartAndWhenTheRunningCountCrossesTheCapNeverByTimer() = runTest {
        val storage = FakeStorage()
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))
        backgroundScope.launch { budget.run() }
        runCurrent()
        assertThat(budget.state.value.updatedMs).isNotNull()

        // Grown storage with no write signal: no check, however long it takes.
        storage.bytes["location_fixes"] = 60 * mb
        advanceTimeBy(24 * 60 * 60_000L)
        runCurrent()
        assertThat(storage.deletes).isEmpty()

        // Write signals add to the running count. The signal that crosses the cap reads the real size.
        val signalsToCrossTheCap = (RecorderCategory.ACTIVITY.capBytes / RecorderBudget.ESTIMATED_BYTES_PER_CHANGE).toInt() + 1
        repeat(signalsToCrossTheCap) {
            storage.written.emit(RecorderCategory.ACTIVITY.tables)
            runCurrent()
        }
        assertThat(storage.deletes.single().first).isEqualTo(RecorderCategory.ACTIVITY.tables)
    }

    @Test
    fun writesBelowTheCapGiveNoRealRead() = runTest {
        val storage = FakeStorage()
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))
        backgroundScope.launch { budget.run() }
        runCurrent()
        val reads = storage.usageReads

        repeat(5) {
            storage.written.emit(RecorderCategory.ACTIVITY.tables)
            runCurrent()
        }

        assertThat(storage.usageReads).isEqualTo(reads)
    }

    @Test
    fun theStateShowsUseCapRetentionAndOldestRow() = runTest {
        val storage = FakeStorage().apply {
            bytes["events"] = 10 * mb
            oldest["events"] = 1_000L
        }
        val preferences = FakePreferenceStore()
        preferences.set(KeepHistoryPrefs.RAW_DAYS, 14)
        preferences.set(KeepHistoryPrefs.ROLLUP_DAYS, 365)
        val budget = RecorderBudget(storage, preferences, TestClock(this))

        budget.check()

        val states = budget.state.value.categories.associateBy { it.category }
        val events = states.getValue(RecorderCategory.EVENTS)
        assertThat(events.bytesUsed).isEqualTo(10 * mb)
        assertThat(events.capBytes).isEqualTo(300 * mb)
        assertThat(events.retention).isEqualTo(14.days)
        assertThat(events.oldestRowMs).isEqualTo(1_000L)
        assertThat(states.getValue(RecorderCategory.ROLLUPS).retention).isEqualTo(365.days)
        assertThat(states.getValue(RecorderCategory.SIGNAL).oldestRowMs).isNull()
    }

    @Test
    fun theStateRefreshesAtMostOncePerMinute() = runTest {
        val storage = FakeStorage()
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        assertThat(budget.refresh()).isTrue()
        advanceTimeBy(59_000L)
        assertThat(budget.refresh()).isFalse()
        advanceTimeBy(1_000L)
        assertThat(budget.refresh()).isTrue()
    }

    @Test
    fun storageFailuresGiveUnknownValuesAndAreCounted() = runTest {
        val storage = FakeStorage().apply { failUsage = true }
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        budget.check()

        assertThat(budget.state.value.categories.all { it.bytesUsed == null && it.oldestRowMs == null }).isTrue()
        assertThat(budget.failures).isAtLeast(RecorderCategory.entries.size.toLong())
        assertThat(storage.deletes).isEmpty()
    }

    @Test
    fun invalidSettingsReadAsTheDefaults() = runTest {
        val preferences = FakePreferenceStore()
        preferences.set(KeepHistoryPrefs.RAW_DAYS, 5)
        val budget = RecorderBudget(FakeStorage(), preferences, TestClock(this))

        budget.check()

        val events = budget.state.value.categories.single { it.category == RecorderCategory.EVENTS }
        assertThat(events.retention).isEqualTo(7.days)
    }

    @Test
    fun everyRecorderTableHasARetentionRule() {
        val rules = RecorderRetention.rules(rawDays = 3, rollupDays = 180).associateBy { it.table }

        val fixed = listOf("modem_restarts", "monitoring_gaps", "cells")
        val expected = RecorderCategory.entries.flatMap { it.tables } + fixed
        assertThat(rules.keys).containsExactlyElementsIn(expected)
        assertThat(rules.getValue("events").window).isEqualTo(3.days)
        assertThat(rules.getValue("events").pinAware).isTrue()
        assertThat(rules.getValue("cell_sample_rollups").window).isEqualTo(180.days)
        assertThat(rules.getValue("cell_sample_rollups").timeColumn).isEqualTo("minute_ms")
        assertThat(rules.getValue("cell_sample_rollups").pinAware).isFalse()
        assertThat(rules.getValue("net_type_spans").window).isEqualTo(90.days)
        assertThat(rules.getValue("net_type_spans").timeColumn).isEqualTo("start_ms")
        assertThat(rules.getValue("monitoring_gaps").window).isEqualTo(90.days)
    }

    @Test
    fun theCapsMatchTheBudgetTable() {
        assertThat(RecorderCategory.entries.sumOf { it.capBytes }).isEqualTo(530 * mb)
        assertThat(KeepHistoryPrefs.rawDays(30)).isEqualTo(30)
        assertThat(KeepHistoryPrefs.rollupDays(31)).isEqualTo(KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS)
    }

    @Test
    fun theStateGivesThePinnedSizeAndWarnsAboveTwoHundredMegabytes() = runTest {
        val storage = FakeStorage().apply { pinned = 200 * mb }
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        budget.check()
        assertThat(budget.state.value.pinnedBytes).isEqualTo(200 * mb)
        assertThat(budget.state.value.pinnedOverLimit).isFalse()

        storage.pinned = 200 * mb + 1
        budget.check()
        assertThat(budget.state.value.pinnedOverLimit).isTrue()
    }

    @Test
    fun anUnreadablePinnedSizeIsNotKnownAndGivesNoWarning() = runTest {
        val storage = FakeStorage().apply { pinned = null }
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        budget.check()

        assertThat(budget.state.value.pinnedBytes).isNull()
        assertThat(budget.state.value.pinnedOverLimit).isFalse()
        assertThat(budget.failures).isEqualTo(1L)
    }

    @Test
    fun pinnedDataIsNeverTrimmed() = runTest {
        val storage = FakeStorage().apply {
            bytes["events"] = 100 * mb
            pinned = 900 * mb
        }
        val budget = RecorderBudget(storage, FakePreferenceStore(), TestClock(this))

        budget.check()

        assertThat(storage.deletes).isEmpty()
    }
}
