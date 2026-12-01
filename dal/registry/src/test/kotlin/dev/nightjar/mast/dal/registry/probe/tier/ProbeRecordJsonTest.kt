package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import org.junit.Test

/** The stored probe record: a round trip keeps every field, a damaged record reads as none. */
class ProbeRecordJsonTest {

    private fun record(): ProbeRecord {
        val before = TierFixtures.report()
        val after = TierFixtures.report(overrides = mapOf(ProbeCheck.OTA_LOG_MODE to CheckStatus.NOT_SUPPORTED))
        val tier = TierRules.assign(after, referenceProfile = true)
        return ProbeRecord(
            report = after,
            tier = tier,
            trigger = ProbeTriggerState.of("TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys", "TEST.MODEM.1.0", 1),
            reasons = listOf(ReprobeReason.EXT_BUILD_ID_CHANGED, ReprobeReason.USER_REQUEST),
            diff = ProbeDiffer.diff(before, Tier.T2, after, tier.tier),
        )
    }

    @Test
    fun roundTripKeepsEveryField() {
        val original = record()
        assertThat(original.tier.tier).isEqualTo(Tier.T1)
        assertThat(ProbeRecordJson.decode(ProbeRecordJson.encode(original))).isEqualTo(original)
    }

    @Test
    fun roundTripOfAFirstRunRecord() {
        val first = record().copy(reasons = listOf(ReprobeReason.FIRST_RUN), diff = ProbeDiff.NO_PREVIOUS)
        assertThat(ProbeRecordJson.decode(ProbeRecordJson.encode(first))).isEqualTo(first)
    }

    @Test
    fun storedTextHoldsNoRawTriggerValue() {
        val json = ProbeRecordJson.encode(record())
        assertThat(json).doesNotContain("release-keys")
        assertThat(json).doesNotContain("TEST.MODEM.1.0\"")
    }

    @Test
    fun damagedRecordsDecodeToNull() {
        val good = ProbeRecordJson.encode(record())
        val damaged = listOf(
            "",
            "{}",
            good.dropLast(2),
            good.replace("\"format\":1", "\"format\":2"),
            good.replace("\"tierRule\":\"diag_reference_profile\"", "\"tierRule\":\"best\""),
            good.replace("\"reasons\":[\"ext_build_id_changed\",\"user_request\"]", "\"reasons\":[]"),
            good.replace("\"hasPrevious\":true", "\"hasPrevious\":\"yes\""),
            good.replace("\"apiLevel\":1", "\"apiLevel\":-1"),
            good.replace("\"kind\":\"tier\"", "\"kind\":\"other\""),
        )
        for (text in damaged) assertThat(ProbeRecordJson.decode(text)).isNull()
    }

    @Test
    fun unknownReasonsAreSkippedButOneMustRemain() {
        val good = ProbeRecordJson.encode(record())
        val mixed = good.replace("\"reasons\":[\"ext_build_id_changed\",", "\"reasons\":[\"future_reason\",")
        assertThat(ProbeRecordJson.decode(mixed)?.reasons).containsExactly(ReprobeReason.USER_REQUEST)
    }
}
