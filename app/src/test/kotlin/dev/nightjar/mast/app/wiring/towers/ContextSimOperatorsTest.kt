package dev.nightjar.mast.app.wiring.towers

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import org.junit.Test

// Synthetic test data only: test PLMNs.

class ContextSimOperatorsTest {
    private val home = Plmn("001", "01")
    private val other = Plmn("310", "260")

    private fun operators(records: ContextRecords) = ContextSimOperators({ records })

    @Test
    fun `a SIM uses the operator of its home network`() {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        records.setHomePlmn(SimSlot(0), home)
        records.setHomePlmn(SimSlot(1), other)
        val operators = operators(records)

        assertThat(operators.uses(SimSlot(0), "001-01")).isTrue()
        assertThat(operators.uses(SimSlot(0), "310-260")).isFalse()
        assertThat(operators.uses(SimSlot(1), "310-260")).isTrue()
    }

    @Test
    fun `a SIM with no known operator uses none`() {
        val operators = operators(ContextRecords(listOf(SimSlot(0))))

        assertThat(operators.uses(SimSlot(0), "001-01")).isFalse()
    }

    @Test
    fun `a slot that the phone does not have uses none`() {
        val operators = operators(ContextRecords(listOf(SimSlot(0))))

        assertThat(operators.uses(SimSlot(3), "001-01")).isFalse()
    }

    @Test
    fun `the operators flow starts with every SIM and follows a change`() = runTest {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val operators = operators(records)

        operators.operators.test {
            assertThat(awaitItem()).containsExactly(0, emptySet<String>(), 1, emptySet<String>())
            records.setHomePlmn(SimSlot(1), other)
            assertThat(awaitItem()).containsExactly(0, emptySet<String>(), 1, setOf("310-260"))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the any source matches every SIM and emits one empty value`() = runTest {
        assertThat(SimOperators.ANY.uses(SimSlot(0), "001-01")).isTrue()
        assertThat(SimOperators.ANY.isPending(SimSlot(0))).isFalse()
        SimOperators.ANY.operators.test {
            assertThat(awaitItem()).isEmpty()
            awaitComplete()
        }
        SimOperators.ANY.pending.test {
            assertThat(awaitItem()).isEmpty()
            awaitComplete()
        }
    }

    // ---- pending operator ----

    private fun info(slot: Int, present: Boolean) =
        SimInfo(slot = SimSlot(slot), present = present, iccidHash = null, imsiHash = null, esim = false)

    private fun withSims(records: ContextRecords, sims: MutableStateFlow<List<SimInfo>>) =
        ContextSimOperators({ records }, { sims })

    private fun registered(sim: Int) = NormalizedEvent(
        seq = 1,
        ts_elapsed_ns = 1_000_000_000L,
        sim = sim,
        registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME),
    )

    @Test
    fun `a present SIM with no operator and no report is pending`() {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val operators = withSims(records, MutableStateFlow(listOf(info(0, present = true), info(1, present = false))))

        assertThat(operators.isPending(SimSlot(0))).isTrue()
        // A slot with no SIM never holds a block.
        assertThat(operators.isPending(SimSlot(1))).isFalse()
    }

    @Test
    fun `a SIM list that is not read yet keeps the SIM pending`() {
        val records = ContextRecords(listOf(SimSlot(0)))
        val operators = withSims(records, MutableStateFlow(emptyList()))

        assertThat(operators.isPending(SimSlot(0))).isTrue()
    }

    @Test
    fun `a slot that the SIM list does not name is not pending once the list is read`() {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val operators = withSims(records, MutableStateFlow(listOf(info(0, present = true))))

        assertThat(operators.isPending(SimSlot(1))).isFalse()
    }

    @Test
    fun `a SIM with a known operator is not pending`() {
        val records = ContextRecords(listOf(SimSlot(0)))
        records.setHomePlmn(SimSlot(0), home)
        val operators = withSims(records, MutableStateFlow(listOf(info(0, present = true))))

        assertThat(operators.isPending(SimSlot(0))).isFalse()
    }

    @Test
    fun `a SIM that reported a state with no operator stops being pending`() {
        val records = ContextRecords(listOf(SimSlot(0)))
        val operators = withSims(records, MutableStateFlow(listOf(info(0, present = true))))
        assertThat(operators.isPending(SimSlot(0))).isTrue()

        records.apply(registered(0))

        // The operator is unknown for real: the SIM must not hold a block for ever.
        assertThat(operators.isPending(SimSlot(0))).isFalse()
    }

    @Test
    fun `a record that does not exist is not pending`() {
        val operators = withSims(ContextRecords(listOf(SimSlot(0))), MutableStateFlow(emptyList()))

        assertThat(operators.isPending(SimSlot(3))).isFalse()
    }

    @Test
    fun `the pending flow follows the operator, the report and the SIM list`() = runTest {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val sims = MutableStateFlow(listOf(info(0, present = true), info(1, present = true)))
        val operators = withSims(records, sims)

        operators.pending.test {
            assertThat(awaitItem()).containsExactly(0, 1)
            records.setHomePlmn(SimSlot(1), other)
            assertThat(awaitItem()).containsExactly(0)
            sims.value = listOf(info(0, present = false), info(1, present = true))
            assertThat(awaitItem()).isEmpty()
            sims.value = listOf(info(0, present = true), info(1, present = true))
            assertThat(awaitItem()).containsExactly(0)
            records.apply(registered(0))
            assertThat(awaitItem()).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
