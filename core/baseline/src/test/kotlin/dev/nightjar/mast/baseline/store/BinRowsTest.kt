package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.SavedBin
import dev.nightjar.mast.dal.api.model.Plmn
import org.junit.Test

class BinRowsTest {

    @Test
    fun `network text parses only as MCC-MNC`() {
        assertThat(BinRows.parsePlmn("001-01")).isEqualTo(Plmn("001", "01"))
        assertThat(BinRows.parsePlmn("001-001")).isEqualTo(Plmn("001", "001"))
        for (bad in listOf("", "-", "00101", "001-", "-01", "001-01-1", "0a1-01", "001-0001", "1-01")) {
            assertThat(BinRows.parsePlmn(bad)).isNull()
        }
    }

    @Test
    fun `a saved bin and its row map both ways`() {
        val saved = SavedBin(rereadsClusterA, 10, byteArrayOf(1, 2, 3))

        val row = BinRows.toStored(saved, LearningInfo(learning = false, days = 9), nowMs = NOW)

        assertThat(row.areaKey).isEqualTo("lte:001-01:enb:1")
        assertThat(row.metric).isEqualTo("si_rereads_per_hour")
        assertThat(row.learningState).isEqualTo(StoredBin.READY)
        assertThat(row.learningDays).isEqualTo(9)
        assertThat(BinRows.toSaved(row)).isEqualTo(saved)
    }

    @Test
    fun `an empty area key maps to the operator-wide key`() {
        val saved = SavedBin(rereadsA, 10, byteArrayOf(1))

        val row = BinRows.toStored(saved, LearningInfo(learning = true, days = 0), nowMs = NOW)

        assertThat(row.areaKey).isEmpty()
        assertThat(row.learningState).isEqualTo(StoredBin.LEARNING)
        assertThat(BinRows.toSaved(row)?.key?.clusterKey).isNull()
    }

    @Test
    fun `a row never prints the full SIM hash`() {
        val row = BinRows.toStored(SavedBin(rereadsA, 10, byteArrayOf(1)), LearningInfo(true, 0), NOW)

        assertThat(row.toString()).doesNotContain(SIM_A)
    }

    @Test
    fun `a stored bin keeps its own copy of the data`() {
        val data = byteArrayOf(1, 2, 3)
        val row = StoredBin(SIM_A, "001-01", "si_rereads_per_hour", "", 10, data, StoredBin.LEARNING, 0, NOW)

        data[0] = 9
        row.stats[1] = 9

        assertThat(row.stats).isEqualTo(byteArrayOf(1, 2, 3))
    }
}
