package dev.nightjar.mast.app.wiring.oem

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfig
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SaModeRestartTriggerSourceTest {
    private val bus = object : ReconcileTriggerSource {
        override val name: String = "bus"

        override fun triggers(): Flow<ReconcileTrigger> = flowOf(
            ReconcileTrigger(TriggerCause.SIM_CHANGED),
            ReconcileTrigger(TriggerCause.MODEM_RESTART),
        )
    }

    private fun config(delay: Int) = OplusSaModeConfig("oplus_telephony_ext", 49, 50, 1001, 3, 4, delay)

    @Test
    fun `each modem restart gives one more pass after the profile delay`() = runTest {
        val out = SaModeRestartTriggerSource(bus, { config(90) }).triggers().toList()

        assertThat(out).containsExactly(ReconcileTrigger(TriggerCause.MODEM_RESTART))
        assertThat(currentTime).isEqualTo(90_000L)
    }

    @Test
    fun `no profile data or no delay gives no pass`() = runTest {
        assertThat(SaModeRestartTriggerSource(bus, { null }).triggers().toList()).isEmpty()
        assertThat(SaModeRestartTriggerSource(bus, { config(0) }).triggers().toList()).isEmpty()
    }
}
