package dev.nightjar.mast.alerts.digest

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class DigestSchedulerTest {

    private class FakeStore : DigestStore {
        val items = ArrayList<HeldItem>()
        val marks = ArrayList<Triple<List<HeldItem>, Long, Boolean>>()
        var fail = false

        override suspend fun held(): List<HeldItem> {
            if (fail) throw IOException("store closed")
            return items.toList()
        }

        override suspend fun markDigested(items: List<HeldItem>, atMs: Long, delivered: Boolean): Long {
            marks += Triple(items, atMs, delivered)
            this.items.removeAll(items.toSet())
            return marks.size.toLong()
        }
    }

    private class FakeSink : DigestSink {
        val posted = ArrayList<Digest>()
        var result = DigestPostResult.POSTED

        override fun post(digest: Digest): DigestPostResult {
            if (result == DigestPostResult.POSTED) posted += digest
            return result
        }
    }

    private class FakeAlarm : DigestAlarm {
        var atMs: Long? = null
        var windowMs: Long? = null
        var callback: (() -> Unit)? = null
        var sets = 0

        override fun set(atMs: Long, windowMs: Long, onAlarm: () -> Unit) {
            this.atMs = atMs
            this.windowMs = windowMs
            callback = onAlarm
            sets++
        }

        override fun cancel() {
            atMs = null
            callback = null
        }
    }

    private val store = FakeStore()
    private val sink = FakeSink()
    private val alarm = FakeAlarm()
    private val settings = MutableStateFlow(AlertSettings())
    private var now = ms(2026, 11, 23, 22, 0)

    private fun scheduler(scope: CoroutineScope) =
        DigestScheduler(store, sink, alarm, settings, scope, { now }, { ZoneOffset.UTC })

    /** A started scheduler with the alarm armed, as after the first held alert. */
    private fun TestScope.started(): DigestScheduler = scheduler(backgroundScope).also {
        it.start()
        runCurrent()
        it.onItemHeld()
    }

    private fun held(rowId: Long, incident: Long, heldMs: Long, closed: Boolean = false, sim: Int = 0) =
        HeldItem(rowId, IncidentId(incident), Verdict.WORTH_A_LOOK, setOf(SimSlot(sim)), closed, heldMs)

    // --- Scheduling --------------------------------------------------------------------------------

    @Test
    fun `the alarm is set at the next digest time with a fifteen minute window`() = runTest {
        started()

        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 24, 8, 0))
        assertThat(alarm.windowMs).isEqualTo(DigestScheduler.WINDOW_MS)
        assertThat(DigestScheduler.WINDOW_MS).isEqualTo(15L * 60_000L)
    }

    @Test
    fun `with nothing held no alarm is set`() = runTest {
        val scheduler = scheduler(backgroundScope)
        scheduler.start()
        runCurrent()

        assertThat(alarm.atMs).isNull()
        assertThat(alarm.sets).isEqualTo(0)
        assertThat(scheduler.reschedule()).isNull()
        settings.value = AlertSettings(digestMinuteOfDay = AlertSettings.digestAt(6, 30))
        runCurrent()
        assertThat(alarm.sets).isEqualTo(0)
    }

    @Test
    fun `alerts held before the start arm the alarm`() = runTest {
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 23, 21, 0))
        val scheduler = scheduler(backgroundScope)
        scheduler.start()
        runCurrent()

        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 24, 8, 0))
    }

    @Test
    fun `the first held alert arms the alarm and later ones leave it alone`() = runTest {
        val scheduler = scheduler(backgroundScope)
        scheduler.start()
        runCurrent()

        scheduler.onItemHeld()
        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 24, 8, 0))
        val sets = alarm.sets
        scheduler.onItemHeld()
        assertThat(alarm.sets).isEqualTo(sets)
    }

    @Test
    fun `a change of the digest time moves the alarm`() = runTest {
        started()

        settings.value = AlertSettings(digestMinuteOfDay = AlertSettings.digestAt(6, 30))
        runCurrent()

        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 24, 6, 30))
    }

    @Test
    fun `a change of the frequency only does not move the alarm`() = runTest {
        started()
        val sets = alarm.sets

        settings.value = settings.value.copy(frequency = AlertFrequency.FEWER)
        runCurrent()

        assertThat(alarm.sets).isEqualTo(sets)
    }

    @Test
    fun `stop removes the alarm and a later run does not set it again`() = runTest {
        val scheduler = started()

        scheduler.stop()
        scheduler.onAlarm()

        assertThat(alarm.atMs).isNull()
    }

    // --- Delivery with a fake clock --------------------------------------------------------------

    @Test
    fun `at 08 00 one digest lists the items held overnight and marks them`() = runTest {
        val scheduler = started()
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 23, 23, 10))
        store.items += held(2, incident = 11, heldMs = ms(2026, 11, 24, 2, 40), sim = 1)
        now = ms(2026, 11, 24, 8, 3)

        alarm.callback!!.invoke()
        runCurrent()

        val digest = sink.posted.single()
        assertThat(digest.items.map { it.rowId }).containsExactly(1L, 2L).inOrder()
        assertThat(digest.day).isEqualTo(LocalDate.of(2026, 11, 23))
        assertThat(digest.atMs).isEqualTo(now)
        assertThat(store.marks.single().third).isTrue()
        assertThat(store.marks.single().second).isEqualTo(now)
        assertThat(store.items).isEmpty()
        // Nothing is held now: the alarm is removed, not set for the next day.
        assertThat(alarm.atMs).isNull()
        assertThat(scheduler.deliver()).isEqualTo(DigestOutcome.NOTHING_HELD)
    }

    @Test
    fun `a digest with no items is not posted`() = runTest {
        val scheduler = started()
        now = ms(2026, 11, 24, 8, 0)

        val outcome = scheduler.onAlarm()

        assertThat(outcome).isEqualTo(DigestOutcome.NOTHING_HELD)
        assertThat(sink.posted).isEmpty()
        assertThat(store.marks).isEmpty()
        // Nothing is held: the alarm is removed and the phone is not woken again for an empty digest.
        assertThat(alarm.atMs).isNull()
    }

    @Test
    fun `an alarm at the exact digest time with items left is set for the next day`() = runTest {
        val scheduler = started()
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 24, 7, 0))
        sink.result = DigestPostResult.FAILED
        now = ms(2026, 11, 24, 8, 0)

        scheduler.onAlarm()

        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 25, 8, 0))
    }

    @Test
    fun `a blocked digest marks its items as not delivered`() = runTest {
        val scheduler = started()
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 23, 23, 0))
        sink.result = DigestPostResult.BLOCKED

        assertThat(scheduler.onAlarm()).isEqualTo(DigestOutcome.BLOCKED)
        assertThat(store.marks.single().third).isFalse()
        assertThat(store.items).isEmpty()
    }

    @Test
    fun `a failed post keeps the items for the next digest`() = runTest {
        val scheduler = started()
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 23, 23, 0))
        sink.result = DigestPostResult.FAILED

        assertThat(scheduler.onAlarm()).isEqualTo(DigestOutcome.FAILED)
        assertThat(store.marks).isEmpty()
        assertThat(store.items).hasSize(1)

        sink.result = DigestPostResult.POSTED
        assertThat(scheduler.onAlarm()).isEqualTo(DigestOutcome.POSTED)
        assertThat(sink.posted.single().items).hasSize(1)
    }

    @Test
    fun `a store failure is a failed run and the next alarm is still set`() = runTest {
        val scheduler = started()
        store.fail = true
        now = ms(2026, 11, 24, 8, 1)

        assertThat(scheduler.onAlarm()).isEqualTo(DigestOutcome.FAILED)
        assertThat(alarm.atMs).isEqualTo(ms(2026, 11, 25, 8, 0))
    }

    @Test
    fun `an incident held open and then closed is one back to normal item`() = runTest {
        val scheduler = started()
        store.items += held(1, incident = 10, heldMs = ms(2026, 11, 23, 23, 0))
        store.items += held(2, incident = 10, heldMs = ms(2026, 11, 24, 1, 0), closed = true)
        store.items += held(3, incident = 12, heldMs = ms(2026, 11, 24, 0, 30))

        scheduler.deliver()

        val items = sink.posted.single().items
        assertThat(items.map { it.incidentId }).containsExactly(IncidentId(12), IncidentId(10)).inOrder()
        assertThat(items.last().closed).isTrue()
        // Every held row is marked, also the replaced one.
        assertThat(store.marks.single().first.map { it.rowId }).containsExactly(1L, 2L, 3L)
    }

    @Test
    fun `a closed row wins over an open row held at the same time`() {
        val at = ms(2026, 11, 24, 1, 0)
        val items = DigestScheduler.latestPerIncident(listOf(held(5, 10, at, closed = true), held(4, 10, at)))

        assertThat(items.single().closed).isTrue()
    }

    private companion object {
        fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
            ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
    }
}
