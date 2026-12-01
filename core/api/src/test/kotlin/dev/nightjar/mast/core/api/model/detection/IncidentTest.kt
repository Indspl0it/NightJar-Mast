package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import org.junit.Test
import kotlin.test.assertFailsWith

class IncidentTest {

    private fun incident(): Incident {
        val first = testFinding(tsElapsedNs = 1_000L)
        val second = testFinding(rawSeverity = RawSeverity.LOW, tsElapsedNs = 2_000L)
        return Incident(
            id = IncidentId(7L),
            type = IncidentType.ENCRYPTION_OFF,
            verdict = Verdict.WORTH_A_LOOK,
            verdictBeforeGates = Verdict.LIKELY_ATTACK,
            sims = setOf(SimSlot(0)),
            cells = listOf(TEST_CELL),
            startNs = 1_000L,
            endNs = 2_000L,
            startEpochMs = TEST_EPOCH_MS,
            endEpochMs = TEST_EPOCH_MS + 1L,
            open = true,
            foldCount = 2,
            signals = listOf(first, second),
            gatesApplied = setOf(GateId.ATTACH_WINDOW),
            actionsTaken = listOf(TxnId(42L)),
            userVerdict = UserVerdict.NONE,
            reviewed = false,
        )
    }

    @Test
    fun incidentHoldsEveryField() {
        val incident = incident()

        assertThat(incident.id).isEqualTo(IncidentId(7L))
        assertThat(incident.type).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(incident.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(incident.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(incident.sims).containsExactly(SimSlot(0))
        assertThat(incident.cells).containsExactly(TEST_CELL)
        assertThat(incident.startNs).isEqualTo(1_000L)
        assertThat(incident.endNs).isEqualTo(2_000L)
        assertThat(incident.startEpochMs).isEqualTo(TEST_EPOCH_MS)
        assertThat(incident.endEpochMs).isEqualTo(TEST_EPOCH_MS + 1L)
        assertThat(incident.open).isTrue()
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.signals.map { it.signalClass })
            .containsExactly(SignalClass.STRONG, SignalClass.MEDIUM).inOrder()
        assertThat(incident.gatesApplied).containsExactly(GateId.ATTACH_WINDOW)
        assertThat(incident.actionsTaken).containsExactly(TxnId(42L))
        assertThat(incident.userVerdict).isEqualTo(UserVerdict.NONE)
        assertThat(incident.reviewed).isFalse()
    }

    @Test
    fun userFeedbackIsACopy() {
        val marked = incident().copy(userVerdict = UserVerdict.FALSE_ALARM, reviewed = true)

        assertThat(marked.userVerdict).isEqualTo(UserVerdict.FALSE_ALARM)
        assertThat(marked.reviewed).isTrue()
    }

    @Test
    fun incidentRejectsInvalidTimesAndFoldCounts() {
        assertFailsWith<IllegalArgumentException> { incident().copy(startEpochMs = -1L) }
        assertFailsWith<IllegalArgumentException> { incident().copy(endEpochMs = -1L) }
        assertFailsWith<IllegalArgumentException> { incident().copy(endNs = 999L) }
        assertFailsWith<IllegalArgumentException> { incident().copy(foldCount = 0) }
        assertFailsWith<IllegalArgumentException> { incident().copy(sims = emptySet()) }
    }

    @Test
    fun incidentFromAnEarlierBootCanHaveNegativeElapsedTimes() {
        val earlier = incident().copy(startNs = -9_000L, endNs = -1_000L)
        assertThat(earlier.startNs).isEqualTo(-9_000L)

        val acrossReboot = incident().copy(startNs = -9_000L, endNs = 2_000L)
        assertThat(acrossReboot.endNs).isEqualTo(2_000L)
    }

    @Test
    fun wallClockEndIsNotCheckedAgainstStart() {
        val clockJumpedBack = incident().copy(endEpochMs = TEST_EPOCH_MS - 60_000L)
        assertThat(clockJumpedBack.endEpochMs).isLessThan(clockJumpedBack.startEpochMs)
    }

    @Test
    fun deviceWideIncidentUsesTheDeviceSlot() {
        assertThat(incident().copy(sims = setOf(SimSlot.DEVICE)).sims.single().isDevice).isTrue()
    }

    @Test
    fun simsNeverMixTheDeviceWithRealSlots() {
        assertThat(incident().copy(sims = setOf(SimSlot(0), SimSlot(1))).sims).hasSize(2)
        assertFailsWith<IllegalArgumentException> {
            incident().copy(sims = setOf(SimSlot.DEVICE, SimSlot(0)))
        }
        assertFailsWith<IllegalArgumentException> {
            incident().copy(sims = setOf(SimSlot(1), SimSlot.DEVICE, SimSlot(0)))
        }
    }
}
