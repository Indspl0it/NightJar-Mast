package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.registry.probe.checks.ApiResult
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeLimit
import org.junit.Test

/** The diff of a probe report against the previous one. A masked value is "masked", never "same". */
class ProbeDiffTest {

    @Test
    fun noPreviousReportGivesTheEmptyFirstDiff() {
        val diff = ProbeDiffer.diff(null, null, TierFixtures.report(), Tier.T2)
        assertThat(diff).isEqualTo(ProbeDiff.NO_PREVIOUS)
        assertThat(diff.unchanged).isFalse()
    }

    @Test
    fun sameReportIsUnchanged() {
        val report = TierFixtures.report()
        val diff = ProbeDiffer.diff(report, Tier.T2, report, Tier.T2)
        assertThat(diff.entries).isEmpty()
        assertThat(diff.unchanged).isTrue()
    }

    @Test
    fun tierCheckFactAndLimitChangesAreListedInOrder() {
        val before = TierFixtures.report()
        val after = TierFixtures.report(
            overrides = mapOf(ProbeCheck.ROOT to CheckStatus.UNKNOWN),
            extBuildId = "TEST.MODEM.2.0",
        )
        val diff = ProbeDiffer.diff(before, Tier.T2, after, Tier.T4)
        assertThat(diff.entries).containsExactly(
            DiffEntry(DiffKind.TIER, "tier", "T2", "T4"),
            DiffEntry(DiffKind.CHECK, "root", "supported", "unknown"),
            DiffEntry(DiffKind.FACT, "extBuildId", before.facts.extBuildId, "TEST.MODEM.2.0"),
            DiffEntry(DiffKind.LIMIT_ADDED, ProbeLimit.NO_ROOT.key, null, ProbeLimit.NO_ROOT.key),
            DiffEntry(DiffKind.LIMIT_ADDED, ProbeLimit.UNVERIFIED_CHECKS.key, null, ProbeLimit.UNVERIFIED_CHECKS.key),
        ).inOrder()
        val back = ProbeDiffer.diff(after, Tier.T4, before, Tier.T2)
        assertThat(back.entries.filter { it.kind == DiffKind.LIMIT_REMOVED }.map { it.item })
            .containsExactly(ProbeLimit.NO_ROOT.key, ProbeLimit.UNVERIFIED_CHECKS.key)
    }

    @Test
    fun aMaskedValueThatLooksTheSameIsReportedAsMasked() {
        val masked = "BUILD-${Evidence.MASK}0001"
        val before = TierFixtures.report(extBuildId = masked)
        val after = TierFixtures.report(extBuildId = masked)
        val diff = ProbeDiffer.diff(before, Tier.T2, after, Tier.T2)
        assertThat(diff.entries).containsExactly(DiffEntry(DiffKind.FACT_MASKED, "extBuildId", masked, masked))
        assertThat(diff.unchanged).isFalse()
    }

    @Test
    fun aMaskedValueThatChangedVisiblyIsAChange() {
        val before = TierFixtures.report(extBuildId = "BUILD-${Evidence.MASK}0001")
        val after = TierFixtures.report(extBuildId = "BUILD-${Evidence.MASK}0002")
        val diff = ProbeDiffer.diff(before, Tier.T2, after, Tier.T2)
        assertThat(diff.entries.single().kind).isEqualTo(DiffKind.FACT)
    }

    @Test
    fun longValuesAreComparedInFull() {
        val apis = (1..30).associate { "api_number_$it" to ApiResult.WORKS }
        val before = TierFixtures.report().let { it.copy(facts = it.facts.copy(radioApis = apis)) }
        val changed = apis + ("api_number_30" to ApiResult.FAILED)
        val after = before.copy(facts = before.facts.copy(radioApis = changed))
        val diff = ProbeDiffer.diff(before, Tier.T2, after, Tier.T2)
        val entry = diff.entries.single()
        assertThat(entry.item).isEqualTo("radioApis")
        assertThat(entry.to!!.length).isAtMost(Evidence.MAX_CHARS)
    }

    @Test
    fun diffIsBounded() {
        val before = TierFixtures.report(default = CheckStatus.SUPPORTED)
        val after = TierFixtures.report(default = CheckStatus.UNKNOWN, profileId = null, extBuildId = null)
        val diff = ProbeDiffer.diff(before, Tier.T1, after, Tier.T5)
        assertThat(diff.entries.size).isAtMost(ProbeDiff.MAX_ENTRIES)
        // 1 tier + 14 checks + facts + limits stay under the bound here, so nothing is dropped.
        assertThat(diff.droppedCount).isEqualTo(0)
        val tooMany = List(ProbeDiff.MAX_ENTRIES + 1) { DiffEntry(DiffKind.TIER, "t", null, null) }
        val refused = runCatching { ProbeDiff(hasPrevious = true, entries = tooMany) }
        assertThat(refused.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    }
}
