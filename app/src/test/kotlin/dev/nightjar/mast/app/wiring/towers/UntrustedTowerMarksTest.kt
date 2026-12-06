package dev.nightjar.mast.app.wiring.towers

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.autoblock.AppBlock
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class UntrustedTowerMarksTest {
    private val avoid = "avoid_suspect_cell"
    private val sim = SimSlot(0)

    private fun row(id: Long, radio: String = "gsm", mcc: Int = 1, mnc: Int = 1, area: Long = 1234, cid: Long = 5678) =
        TowerRow(id = id, radio = radio, mcc = mcc, mnc = mnc, area = area, cid = cid)

    @Test
    fun `a row becomes a mark with the canonical cell key`() {
        val marks = UntrustedTowerMarks.marksOf(listOf(row(4, radio = "lte", mcc = 1, mnc = 2, area = 77, cid = 9)))

        assertThat(marks).containsExactly(UntrustedMark(4, "lte:001-02:77:9"))
    }

    @Test
    fun `a 3 digit MNC keeps its 3 digits, with or without a leading zero`() {
        val marks = UntrustedTowerMarks.marksOf(
            listOf(
                row(1, radio = "lte", mcc = 1, mnc = 260, area = 7, cid = 8),
                row(2, radio = "lte", mcc = 1, mnc = 4, area = 7, cid = 9).copy(trust = """{"user":"untrusted","mnc_digits":3}"""),
            ),
        )

        assertThat(marks).containsExactly(UntrustedMark(1, "lte:001-260:7:8"), UntrustedMark(2, "lte:001-004:7:9"))
    }

    @Test
    fun `a 2 digit MNC keeps its leading zero`() {
        val marks = UntrustedTowerMarks.marksOf(
            listOf(row(3, radio = "gsm", mcc = 1, mnc = 1).copy(trust = """{"mnc_digits":2,"user":"untrusted"}""")),
        )

        assertThat(marks).containsExactly(UntrustedMark(3, "gsm:001-01:1234:5678"))
    }

    @Test
    fun `a row with a radio that has no cell key is left out`() {
        assertThat(UntrustedTowerMarks.marksOf(listOf(row(1, radio = "wifi")))).isEmpty()
    }

    @Test
    fun `no mark means no trigger`() {
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()))

        assertThat(source.active(avoid, sim)).isNull()
    }

    @Test
    fun `the trigger names the newest marked cell`() {
        val source = UntrustedTowerMarks(MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"), UntrustedMark(5, "umts:001-01:3:4"))))

        val trigger = source.active(avoid, sim)

        assertThat(trigger?.cellKey).isEqualTo("umts:001-01:3:4")
        assertThat(trigger?.id).isEqualTo("untrusted:umts:001-01:3:4")
    }

    @Test
    fun `the trigger is for avoid suspect cell on a real SIM only`() {
        val source = UntrustedTowerMarks(MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"))))

        assertThat(source.active("radio_kill_switch", sim)).isNull()
        assertThat(source.active(avoid, SimSlot.DEVICE)).isNull()
    }

    @Test
    fun `the cell moves to the next mark when the newest mark goes`() {
        val marks = MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"), UntrustedMark(5, "umts:001-01:3:4")))
        val source = UntrustedTowerMarks(marks)

        marks.value = listOf(UntrustedMark(2, "gsm:001-01:1:2"))

        assertThat(source.active(avoid, sim)?.cellKey).isEqualTo("gsm:001-01:1:2")
    }

    private val appBlock = AppBlock("lte:001-01:7:100", null, 1L)

    @Test
    fun `an app block names its cell when the user has no mark`() {
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock))

        val trigger = source.active(avoid, sim)

        assertThat(trigger?.cellKey).isEqualTo("lte:001-01:7:100")
        assertThat(trigger?.id).isEqualTo("auto_block:lte:001-01:7:100")
    }

    @Test
    fun `the mark of the user comes before an app block`() {
        val source = UntrustedTowerMarks(
            MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"))),
            MutableStateFlow(appBlock),
        )

        assertThat(source.active(avoid, sim)?.cellKey).isEqualTo("gsm:001-01:1:2")
    }

    @Test
    fun `an app block is for avoid suspect cell on a real SIM only`() {
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock))

        assertThat(source.active("radio_kill_switch", sim)).isNull()
        assertThat(source.active(avoid, SimSlot.DEVICE)).isNull()
    }

    @Test
    fun `the trigger is on while an app block exists and off when it is lifted`() = runTest {
        val block = MutableStateFlow<AppBlock?>(null)
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), block)

        source.hasMarks.test {
            assertThat(awaitItem()).isFalse()
            block.value = appBlock
            assertThat(awaitItem()).isTrue()
            block.value = null
            assertThat(awaitItem()).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a change of the app block asks the reconciler for a pass`() = runTest {
        val block = MutableStateFlow<AppBlock?>(null)
        val source = UntrustedMarkReconcileSource(UntrustedTowerMarks(MutableStateFlow(emptyList()), block))

        source.triggers().test {
            expectNoEvents()
            block.value = appBlock
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            block.value = null
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a change of the marks asks the reconciler for a pass, and the start value does not`() = runTest {
        val marks = MutableStateFlow(emptyList<UntrustedMark>())
        val source = UntrustedMarkReconcileSource(UntrustedTowerMarks(marks))

        source.triggers().test {
            expectNoEvents()
            marks.value = listOf(UntrustedMark(1, "gsm:001-01:1:2"))
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            marks.value = emptyList()
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ---- hold until loaded ----

    @Test
    fun `the trigger and the reconcile source emit nothing until the marks are loaded`() = runTest {
        val ready = MutableStateFlow(false)
        val block = MutableStateFlow<AppBlock?>(appBlock)
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), block, ready)

        source.hasMarks.test {
            // A block in force before the app stopped: the start values must not say "no mark".
            expectNoEvents()
            ready.value = true
            assertThat(awaitItem()).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
        source.changes.test {
            assertThat(awaitItem().appCell).isEqualTo(appBlock.cellKey)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `before the load nothing reaches the reconcile source and the first loaded value is not a change`() = runTest {
        val ready = MutableStateFlow(false)
        val block = MutableStateFlow<AppBlock?>(null)
        val source = UntrustedMarkReconcileSource(UntrustedTowerMarks(MutableStateFlow(emptyList()), block, ready))

        source.triggers().test {
            expectNoEvents()
            ready.value = true
            expectNoEvents()
            block.value = appBlock
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ---- operator of the SIM ----

    private class FakeOperators(
        initial: Map<Int, Set<String>> = emptyMap(),
        pendingSims: Set<Int> = emptySet(),
    ) : SimOperators {
        val state = MutableStateFlow(initial)
        val pendingState = MutableStateFlow(pendingSims)
        override fun uses(sim: SimSlot, plmn: String): Boolean = plmn in state.value[sim.index].orEmpty()
        override val operators: Flow<Map<Int, Set<String>>> = state
        override fun isPending(sim: SimSlot): Boolean = sim.index in pendingState.value
        override val pending: Flow<Set<Int>> = pendingState
    }

    @Test
    fun `a pending SIM keeps the app block that was in force before the start`() {
        // Right after a start the operator is not known yet. The reconciler must not end the block.
        val operators = FakeOperators(pendingSims = setOf(0))
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators)

        assertThat(source.active(avoid, SimSlot(0))?.cellKey).isEqualTo(appBlock.cellKey)
        assertThat(source.active(avoid, SimSlot(0))?.id).startsWith(UntrustedTowerMarks.APP_BLOCK_ID_PREFIX)
    }

    @Test
    fun `a pending SIM stops holding when it reports no operator`() {
        // A SIM that never reports an operator must not hold the block for ever.
        val operators = FakeOperators(pendingSims = setOf(0))
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators)
        assertThat(source.active(avoid, SimSlot(0))).isNotNull()

        operators.pendingState.value = emptySet()

        assertThat(source.active(avoid, SimSlot(0))).isNull()
    }

    @Test
    fun `a SIM that learns another operator loses the held block`() {
        val operators = FakeOperators(pendingSims = setOf(0))
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators)

        operators.state.value = mapOf(0 to setOf("310-260"))
        operators.pendingState.value = emptySet()

        assertThat(source.active(avoid, SimSlot(0))).isNull()
    }

    @Test
    fun `only a pending SIM holds the block, a SIM with another known operator does not`() {
        val operators = FakeOperators(mapOf(1 to setOf("310-260")), pendingSims = setOf(0))
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators)

        assertThat(source.active(avoid, SimSlot(0))?.cellKey).isEqualTo(appBlock.cellKey)
        assertThat(source.active(avoid, SimSlot(1))).isNull()
    }

    @Test
    fun `a SIM that leaves the pending state asks the reconciler for a pass while the app block is used`() = runTest {
        val operators = FakeOperators(pendingSims = setOf(0))
        val source = UntrustedMarkReconcileSource(
            UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators),
        )

        source.triggers().test {
            expectNoEvents()
            // The SIM reported with no operator: the held block gets checked again.
            operators.pendingState.value = emptySet()
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a pending change asks for nothing while the mark of the user is used`() = runTest {
        val operators = FakeOperators(pendingSims = setOf(0))
        val source = UntrustedMarkReconcileSource(
            UntrustedTowerMarks(
                MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"))),
                MutableStateFlow(appBlock),
                operators = operators,
            ),
        )

        source.triggers().test {
            expectNoEvents()
            operators.pendingState.value = emptySet()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an app block reaches only the SIM that uses the operator of the tower`() {
        val operators = FakeOperators(mapOf(0 to setOf("001-01"), 1 to setOf("310-260")))
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators)

        assertThat(source.active(avoid, SimSlot(0))?.cellKey).isEqualTo(appBlock.cellKey)
        assertThat(source.active(avoid, SimSlot(1))).isNull()
    }

    @Test
    fun `a SIM with an unknown operator gets no app block`() {
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = FakeOperators())

        assertThat(source.active(avoid, SimSlot(0))).isNull()
    }

    @Test
    fun `the mark of the user reaches every SIM whatever the operator`() {
        val operators = FakeOperators(mapOf(0 to setOf("310-260"), 1 to setOf("310-260")))
        val source = UntrustedTowerMarks(
            MutableStateFlow(listOf(UntrustedMark(2, "gsm:001-01:1:2"))),
            MutableStateFlow(appBlock),
            operators = operators,
        )

        assertThat(source.active(avoid, SimSlot(0))?.cellKey).isEqualTo("gsm:001-01:1:2")
        assertThat(source.active(avoid, SimSlot(1))?.cellKey).isEqualTo("gsm:001-01:1:2")
    }

    @Test
    fun `a tower with no operator in its key reaches every SIM`() {
        val local = AppBlock("gsm:local:512:34", null, 1L)
        val source = UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(local), operators = FakeOperators())

        assertThat(source.active(avoid, SimSlot(0))?.cellKey).isEqualTo("gsm:local:512:34")
        assertThat(source.active(avoid, SimSlot(1))?.cellKey).isEqualTo("gsm:local:512:34")
    }

    @Test
    fun `the operator of a tower comes from its key`() {
        assertThat(UntrustedTowerMarks.plmnOf("lte:001-01:7:100")).isEqualTo("001-01")
        assertThat(UntrustedTowerMarks.plmnOf("gsm:310-260:7:100")).isEqualTo("310-260")
        assertThat(UntrustedTowerMarks.plmnOf("lte:001-004:7:9")).isEqualTo("001-004")
        assertThat(UntrustedTowerMarks.plmnOf("gsm:local:512:34")).isNull()
        assertThat(UntrustedTowerMarks.plmnOf("garbage")).isNull()
    }

    @Test
    fun `a change of the operator of a SIM asks the reconciler for a pass while the app block is used`() = runTest {
        val operators = FakeOperators(mapOf(0 to emptySet(), 1 to setOf("310-260")))
        val source = UntrustedMarkReconcileSource(
            UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(appBlock), operators = operators),
        )

        source.triggers().test {
            expectNoEvents()
            // The SIM learns its operator: the block now reaches it.
            operators.state.value = mapOf(0 to setOf("001-01"), 1 to setOf("310-260"))
            assertThat(awaitItem().cause).isEqualTo(TriggerCause.TRIGGER)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a change of the operator asks for nothing while no app block is used`() = runTest {
        val operators = FakeOperators(mapOf(0 to emptySet()))
        val source = UntrustedMarkReconcileSource(UntrustedTowerMarks(MutableStateFlow(emptyList()), MutableStateFlow(null), operators = operators))

        source.triggers().test {
            expectNoEvents()
            operators.state.value = mapOf(0 to setOf("001-01"))
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
