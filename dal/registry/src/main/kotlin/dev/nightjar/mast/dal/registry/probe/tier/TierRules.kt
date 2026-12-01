package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogMode
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport
import dev.nightjar.mast.dal.registry.profile.ProfileSelection

/** The tier rule that gave a tier. [key] is the stable name in the stored record. */
enum class TierRule(val key: String, val tier: Tier) {
    /** No root or no DIAG, and every radio interface security API works. */
    NO_DIAG_RADIO_INTERFACE_WORKS("no_diag_radio_interface_works", Tier.T4),

    /** No root or no DIAG, and the radio interface security APIs do not all work. */
    NO_DIAG("no_diag", Tier.T5),

    /** DIAG and plain radio and network messages in the modem log. */
    DIAG_PLAINTEXT("diag_plaintext", Tier.T2),

    /** DIAG, encrypted or unknown log mode, a matched reference profile and its extension present. */
    DIAG_REFERENCE_PROFILE("diag_reference_profile", Tier.T1),

    /** DIAG, encrypted or unknown log mode, and no matched reference profile with its extension. */
    DIAG_OTHER("diag_other", Tier.T3),
    ;

    companion object {
        /** The rule for [key], or null for an unknown key. */
        fun fromKey(key: String): TierRule? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The tier of the phone and the rule that gave it.
 *
 * @property rule The rule. Its [TierRule.tier] is [tier].
 */
data class TierDecision(val rule: TierRule) {
    /** The tier. */
    val tier: Tier
        get() = rule.tier
}

/**
 * Assigns the data-source tier from a probe report.
 *
 * The rules, in this order:
 * 1. No root or no DIAG, and the radio interface security APIs work: T4.
 * 2. No root or no DIAG otherwise: T5.
 * 3. DIAG and plaintext log mode: T2.
 * 4. DIAG, encrypted or unknown log mode, an automatically matched profile with the tier hint
 *    `reference`, and its device-family extension present: T1.
 * 5. DIAG, encrypted or unknown log mode, otherwise: T3.
 *
 * A check counts only when its status is [CheckStatus.SUPPORTED]. Unknown, partial and not
 * supported all count as absent, so an unknown result never gives a higher tier.
 */
object TierRules {
    /** The profile tier hint that allows T1. */
    const val REFERENCE_TIER_HINT: String = "reference"

    /** The tier for [report] with [selection] as the profile selection of this phone (null when none). */
    fun assign(report: ProbeReport, selection: ProfileSelection?): TierDecision =
        assign(report, isReferenceProfile(report, selection))

    /** The tier for [report]. [referenceProfile] is true when [isReferenceProfile] holds. */
    fun assign(report: ProbeReport, referenceProfile: Boolean): TierDecision {
        val root = report.status(ProbeCheck.ROOT) == CheckStatus.SUPPORTED
        val diag = report.status(ProbeCheck.DIAG) == CheckStatus.SUPPORTED
        if (!root || !diag) {
            val radioWorks = report.status(ProbeCheck.RADIO_INTERFACE) == CheckStatus.SUPPORTED
            return TierDecision(if (radioWorks) TierRule.NO_DIAG_RADIO_INTERFACE_WORKS else TierRule.NO_DIAG)
        }
        // The log mode is plaintext only when the check confirmed it. Unknown counts as encrypted.
        val plaintext = report.status(ProbeCheck.OTA_LOG_MODE) == CheckStatus.SUPPORTED &&
            report.facts.otaLogMode == OtaLogMode.PLAINTEXT
        if (plaintext) return TierDecision(TierRule.DIAG_PLAINTEXT)
        val extension = report.status(ProbeCheck.OEM_EXTENSION) == CheckStatus.SUPPORTED
        return TierDecision(if (referenceProfile && extension) TierRule.DIAG_REFERENCE_PROFILE else TierRule.DIAG_OTHER)
    }

    /**
     * True when [selection] is an automatic match (not an override, not the generic profile), its
     * tier hint is `reference`, it names a device-family extension, and [report] was made with the
     * same profile.
     */
    fun isReferenceProfile(report: ProbeReport, selection: ProfileSelection?): Boolean {
        if (selection == null || selection.origin != ProfileSelection.Origin.MATCHED) return false
        val profile = selection.profile?.profile ?: return false
        return profile.tierHint == REFERENCE_TIER_HINT &&
            !profile.oemExtension.isNullOrBlank() &&
            profile.profile == report.facts.profileId
    }
}
