package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogMode
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFixtures
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import org.junit.Test

/** The tier rules as a table. Unknown, partial and not supported never give a higher tier. */
class TierRulesTest {

    private data class Row(
        val name: String,
        val root: CheckStatus,
        val diag: CheckStatus,
        val radio: CheckStatus,
        val ota: CheckStatus,
        val oem: CheckStatus,
        val reference: Boolean,
        val expected: Tier,
    )

    private val s = CheckStatus.SUPPORTED
    private val p = CheckStatus.PARTIAL
    private val n = CheckStatus.NOT_SUPPORTED
    private val u = CheckStatus.UNKNOWN

    private val table = listOf(
        Row("no root, radio interface works", n, s, s, s, s, true, Tier.T4),
        Row("no DIAG, radio interface works", s, n, s, s, s, true, Tier.T4),
        Row("unknown root, radio interface works", u, s, s, s, s, true, Tier.T4),
        Row("unknown DIAG, radio interface works", s, u, s, s, s, true, Tier.T4),
        Row("no root, radio interface partial", n, s, p, s, s, true, Tier.T5),
        Row("no DIAG, radio interface unknown", s, n, u, s, s, true, Tier.T5),
        Row("no root, no DIAG, radio interface not supported", n, n, n, n, n, false, Tier.T5),
        Row("DIAG and plaintext", s, s, s, s, n, false, Tier.T2),
        Row("DIAG and plaintext beats reference", s, s, s, s, s, true, Tier.T2),
        Row("DIAG, encrypted, reference with extension", s, s, s, n, s, true, Tier.T1),
        Row("DIAG, unknown mode, reference with extension", s, s, s, u, s, true, Tier.T1),
        Row("DIAG, encrypted, reference, extension partial", s, s, s, n, p, true, Tier.T3),
        Row("DIAG, encrypted, reference, extension unknown", s, s, s, n, u, true, Tier.T3),
        Row("DIAG, encrypted, extension, no reference", s, s, s, n, s, false, Tier.T3),
        Row("DIAG, unknown mode, nothing else", s, s, n, u, n, false, Tier.T3),
    )

    @Test
    fun tierTable() {
        for (row in table) {
            val report = TierFixtures.report(
                overrides = mapOf(
                    ProbeCheck.ROOT to row.root,
                    ProbeCheck.DIAG to row.diag,
                    ProbeCheck.RADIO_INTERFACE to row.radio,
                    ProbeCheck.OTA_LOG_MODE to row.ota,
                    ProbeCheck.OEM_EXTENSION to row.oem,
                ),
            )
            val decision = TierRules.assign(report, row.reference)
            assertWithMessage(row.name).that(decision.tier).isEqualTo(row.expected)
            assertThat(decision.rule.tier).isEqualTo(decision.tier)
        }
    }

    @Test
    fun plaintextNeedsTheCheckAndTheFact() {
        // A supported check with a fact that is not plaintext does not count as plaintext.
        val report = TierFixtures.report(otaLogMode = OtaLogMode.UNKNOWN)
        assertThat(TierRules.assign(report, false).tier).isEqualTo(Tier.T3)
    }

    @Test
    fun referenceNeedsAnAutomaticMatchWithTheReferenceHint() {
        val report = TierFixtures.report()
        assertThat(TierRules.isReferenceProfile(report, TierFixtures.selection())).isTrue()
        assertThat(TierRules.isReferenceProfile(report, null)).isFalse()
        for (origin in listOf(
            ProfileSelection.Origin.OVERRIDE_BUNDLED,
            ProfileSelection.Origin.OVERRIDE_IMPORTED,
            ProfileSelection.Origin.NO_MATCH,
        )) {
            assertThat(TierRules.isReferenceProfile(report, TierFixtures.selection(origin = origin))).isFalse()
        }
        val noHint = TierFixtures.selection(
            profile = ProbeFixtures.profile(id = TierFixtures.PROFILE_ID, tierHint = null),
        )
        assertThat(TierRules.isReferenceProfile(report, noHint)).isFalse()
        val noExtension = TierFixtures.selection(
            profile = ProbeFixtures.profile(id = TierFixtures.PROFILE_ID, oemExtension = null),
        )
        assertThat(TierRules.isReferenceProfile(report, noExtension)).isFalse()
    }

    @Test
    fun referenceNeedsTheReportOfTheSameProfile() {
        val otherProfile = TierFixtures.report(profileId = "other-profile")
        assertThat(TierRules.isReferenceProfile(otherProfile, TierFixtures.selection())).isFalse()
        val noProfile = TierFixtures.report(profileId = null)
        assertThat(TierRules.isReferenceProfile(noProfile, TierFixtures.selection())).isFalse()
    }

    @Test
    fun selectionOverloadAppliesTheReferenceCheck() {
        val encrypted = TierFixtures.report(overrides = mapOf(ProbeCheck.OTA_LOG_MODE to CheckStatus.NOT_SUPPORTED))
        assertThat(TierRules.assign(encrypted, TierFixtures.selection()).tier).isEqualTo(Tier.T1)
        val override = TierFixtures.selection(origin = ProfileSelection.Origin.OVERRIDE_IMPORTED)
        assertThat(TierRules.assign(encrypted, override).tier).isEqualTo(Tier.T3)
    }
}
