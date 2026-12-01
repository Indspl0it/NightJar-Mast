package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestKeys.SIM_A
import dev.nightjar.mast.baseline.stats.TestKeys.TEST_PLMN
import org.junit.Test
import kotlin.test.assertFailsWith

class BaselineKeyTest {

    @Test
    fun `every design metric exists with its kind and binning`() {
        assertThat(BaselineMetric.fromId("si_rereads_per_hour")?.kind).isEqualTo(MetricKind.COUNT)
        assertThat(BaselineMetric.fromId("identity_exposure_per_connection")?.kind).isEqualTo(MetricKind.RATIO)
        assertThat(BaselineMetric.fromId("rejects_per_hour")?.qualifier).isEqualTo(BaselineMetric.QualifierKind.CAUSE_CLASS)
        assertThat(BaselineMetric.fromId("log_packets_per_idle_minute")?.unitMs).isEqualTo(BinCalendar.MINUTE_MS)
        assertThat(BaselineMetric.fromId("log_bytes_per_idle_minute")?.kind).isEqualTo(MetricKind.AMOUNT)
        assertThat(BaselineMetric.fromId("si_rereads_per_hour")?.binning).isEqualTo(MetricBinning.WEEKDAY_HOUR)
        assertThat(BaselineMetric.fromId("crashes_per_week")?.binning).isEqualTo(MetricBinning.WEEK)
        assertThat(BaselineMetric.fromId("rlf_per_hour")?.kind).isEqualTo(MetricKind.COUNT)
        assertThat(BaselineMetric.fromId("unknown_metric")).isNull()
        assertThat(MetricBinning.WEEKDAY_HOUR.binCount).isEqualTo(168)
    }

    @Test
    fun `metric names are lower snake case for analyzer descriptors`() {
        val pattern = Regex("[a-z][a-z0-9_]*")
        BaselineMetric.entries.forEach { assertThat(pattern.matches(it.id)).isTrue() }
        assertThat(BaselineMetric.entries.map { it.id }.toSet()).hasSize(BaselineMetric.entries.size)
    }

    @Test
    fun `qualifier is required or forbidden by metric`() {
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.REJECTS_PER_HOUR) }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.SI_REREADS_PER_HOUR, "x") }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.LOG_PACKETS_PER_IDLE_MINUTE, "B0C0") }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.LOG_PACKETS_PER_IDLE_MINUTE, "12345") }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.REJECTS_PER_HOUR, "Bad Class") }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.REJECTS_PER_HOUR, "") }
        assertFailsWith<IllegalArgumentException> { MetricId(BaselineMetric.REJECTS_PER_HOUR, "a".repeat(33)) }
        assertThat(MetricId(BaselineMetric.REJECTS_PER_HOUR, "congestion").key).isEqualTo("rejects_per_hour:congestion")
        assertThat(MetricId(BaselineMetric.SI_REREADS_PER_HOUR).key).isEqualTo("si_rereads_per_hour")
    }

    @Test
    fun `metric id text round trips and bad text gives null`() {
        val ids = listOf(
            MetricId(BaselineMetric.SI_REREADS_PER_HOUR),
            MetricId(BaselineMetric.REJECTS_PER_HOUR, "identity"),
            MetricId(BaselineMetric.LOG_BYTES_PER_IDLE_MINUTE, "b0c0"),
        )
        ids.forEach { assertThat(MetricId.parse(it.key)).isEqualTo(it) }
        assertThat(MetricId.parse("")).isNull()
        assertThat(MetricId.parse("nope")).isNull()
        assertThat(MetricId.parse("rejects_per_hour")).isNull()
        assertThat(MetricId.parse("si_rereads_per_hour:extra")).isNull()
        assertThat(MetricId.parse("log_packets_per_idle_minute:zz")).isNull()
    }

    @Test
    fun `cluster keys from the tower clusterer are accepted as they are`() {
        listOf("lte:001-01:enb:1", "nr:001-01:site:5", "nr:001-01:cell:7", "gsm:001-01:cell:10:20").forEach {
            assertThat(TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = it).clusterKey).isEqualTo(it)
        }
        assertThat(TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR).clusterKey).isNull()
    }

    @Test
    fun `operator wide and cluster keys are different baselines`() {
        val wide = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR)
        val cluster = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:1")
        assertThat(wide).isNotEqualTo(cluster)
    }

    @Test
    fun `bad key parts are rejected`() {
        val metric = MetricId(BaselineMetric.SI_REREADS_PER_HOUR)
        assertFailsWith<IllegalArgumentException> { BaselineKey("", TEST_PLMN, metric) }
        assertFailsWith<IllegalArgumentException> { BaselineKey("ab cd", TEST_PLMN, metric) }
        assertFailsWith<IllegalArgumentException> { BaselineKey("a".repeat(129), TEST_PLMN, metric) }
        assertFailsWith<IllegalArgumentException> { BaselineKey(SIM_A, TEST_PLMN, metric, "") }
        assertFailsWith<IllegalArgumentException> { BaselineKey(SIM_A, TEST_PLMN, metric, "lte 1") }
        assertFailsWith<IllegalArgumentException> { BaselineKey(SIM_A, TEST_PLMN, metric, "x".repeat(129)) }
    }

    @Test
    fun `key text never holds the full sim hash`() {
        val text = TestKeys.rereads.toString()
        assertThat(text).doesNotContain(SIM_A)
        assertThat(text).contains(SIM_A.takeLast(4))
        assertThat(TestKeys.rereads.isForSim(SIM_A)).isTrue()
        assertThat(TestKeys.rereads.isForSim(TestKeys.SIM_B)).isFalse()
    }
}
