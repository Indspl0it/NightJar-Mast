package dev.nightjar.mast.app.wiring.towers

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.store.api.TowerRow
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
}
