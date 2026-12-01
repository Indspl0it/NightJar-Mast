package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class ModemRestartCounterTest {
    private class Source(private val causes: List<TriggerCause>) : ReconcileTriggerSource {
        override val name: String = "test"

        override fun triggers(): Flow<ReconcileTrigger> = flowOf(*causes.map { ReconcileTrigger(it) }.toTypedArray())
    }

    @Test
    fun `each modem restart raises the number before its pass`() = runTest {
        var boots = 7L
        val counter = ModemRestartCounter(Source(listOf(TriggerCause.MODEM_RESTART, TriggerCause.BOOT, TriggerCause.MODEM_RESTART))) { boots }
        val before = counter.count()
        val seen = mutableListOf<Long>()

        counter.triggers().collect { seen += counter.count() }

        assertThat(seen).containsExactly(before + 1, before + 2).inOrder()
        assertThat(counter.triggers().toList()).hasSize(2)
    }

    @Test
    fun `with the persistent total the pass does not count a restart a second time`() = runTest {
        val total = AtomicLong(40L)
        val counter = ModemRestartCounter(
            Source(listOf(TriggerCause.MODEM_RESTART, TriggerCause.MODEM_RESTART)),
            restartTotal = total::get,
        ) { 7L }
        val seen = mutableListOf<Long>()

        counter.triggers().collect {
            // The client raised the total once for each restart, before the pass.
            total.incrementAndGet()
            seen += counter.count()
        }

        assertThat(seen).containsExactly(7_000_041L, 7_000_042L).inOrder()
        assertThat(counter.count()).isEqualTo(7_000_042L)
    }

    @Test
    fun `the persistent total keeps the number after the app process restarts`() {
        val total = AtomicLong(12L)
        val first = ModemRestartCounter(Source(emptyList()), restartTotal = total::get) { 3L }
        val second = ModemRestartCounter(Source(emptyList()), restartTotal = total::get) { 3L }

        total.incrementAndGet()

        assertThat(second.count()).isEqualTo(first.count())
        assertThat(second.count()).isEqualTo(3_000_013L)
    }

    @Test
    fun `a phone reboot raises the number too`() {
        var boots = 7L
        val counter = ModemRestartCounter(Source(emptyList())) { boots }
        val before = counter.count()

        boots = 8L

        assertThat(counter.count()).isGreaterThan(before)
    }
}
