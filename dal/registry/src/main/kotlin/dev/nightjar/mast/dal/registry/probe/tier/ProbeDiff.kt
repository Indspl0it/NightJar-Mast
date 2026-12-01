package dev.nightjar.mast.dal.registry.probe.tier

import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFacts
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReport

/** The kind of one difference between two probe reports. [key] is the stable stored name. */
enum class DiffKind(val key: String) {
    /** The status of a check changed. */
    CHECK("check"),

    /** A value that a check read changed. */
    FACT("fact"),

    /**
     * A value holds the identifier mask in both reports and looks the same. The hidden digits can
     * differ, so the probe cannot tell whether the value changed.
     */
    FACT_MASKED("fact_masked"),

    /** A limit is new. */
    LIMIT_ADDED("limit_added"),

    /** A limit is gone. */
    LIMIT_REMOVED("limit_removed"),

    /** The tier changed. */
    TIER("tier"),
    ;

    companion object {
        /** The kind for [key], or null for an unknown key. */
        fun fromKey(key: String): DiffKind? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One difference.
 *
 * @property kind The kind.
 * @property item The check, fact, limit or `tier`.
 * @property from The previous value, or null when it had none.
 * @property to The new value, or null when it has none.
 */
data class DiffEntry(val kind: DiffKind, val item: String, val from: String?, val to: String?)

/**
 * The differences of a probe report against the previous one.
 *
 * @property hasPrevious False when no previous report existed. [entries] is then empty.
 * @property entries The differences, at most [MAX_ENTRIES], in a fixed order: tier, checks, facts,
 *   limits.
 * @property droppedCount The differences that did not fit in [entries].
 */
data class ProbeDiff(val hasPrevious: Boolean, val entries: List<DiffEntry>, val droppedCount: Int = 0) {
    init {
        require(entries.size <= MAX_ENTRIES) { "A diff holds at most $MAX_ENTRIES entries" }
        require(droppedCount >= 0) { "droppedCount must not be negative" }
        require(hasPrevious || (entries.isEmpty() && droppedCount == 0)) { "A diff without a previous report is empty" }
    }

    /**
     * True when nothing is known to differ. A value that is masked in both reports is not known
     * to be the same, so a diff with a [DiffKind.FACT_MASKED] entry is not unchanged.
     */
    val unchanged: Boolean
        get() = hasPrevious && entries.isEmpty() && droppedCount == 0

    companion object {
        /** The most entries that a diff keeps. */
        const val MAX_ENTRIES: Int = 64

        /** The diff when no previous report exists. */
        val NO_PREVIOUS: ProbeDiff = ProbeDiff(hasPrevious = false, entries = emptyList())
    }
}

/** Compares two probe reports. */
object ProbeDiffer {
    /**
     * The differences of [current] (with tier [currentTier]) against [previous] (with tier
     * [previousTier]). With no previous report it gives [ProbeDiff.NO_PREVIOUS].
     */
    fun diff(previous: ProbeReport?, previousTier: Tier?, current: ProbeReport, currentTier: Tier): ProbeDiff {
        if (previous == null) return ProbeDiff.NO_PREVIOUS
        val all = ArrayList<DiffEntry>()
        if (previousTier != currentTier) all += DiffEntry(DiffKind.TIER, "tier", previousTier?.name, currentTier.name)
        for (now in current.checks) {
            val before = previous.result(now.check).status
            if (before != now.status) all += DiffEntry(DiffKind.CHECK, now.check.key, before.key, now.status.key)
        }
        val beforeFacts = factValues(previous.facts)
        // The full values are compared. Only the stored text is cleaned and shortened.
        for ((name, value) in factValues(current.facts)) {
            val old = beforeFacts[name]
            when {
                old != value -> all += DiffEntry(DiffKind.FACT, name, shown(old), shown(value))

                value != null && value.contains(Evidence.MASK) ->
                    all += DiffEntry(DiffKind.FACT_MASKED, name, shown(old), shown(value))
            }
        }
        for (limit in current.limits - previous.limits.toSet()) {
            all += DiffEntry(DiffKind.LIMIT_ADDED, limit.key, null, limit.key)
        }
        for (limit in previous.limits - current.limits.toSet()) {
            all += DiffEntry(DiffKind.LIMIT_REMOVED, limit.key, limit.key, null)
        }
        val kept = all.take(ProbeDiff.MAX_ENTRIES)
        return ProbeDiff(hasPrevious = true, entries = kept, droppedCount = all.size - kept.size)
    }

    /** Every fact as text, in a fixed order. Null means the fact was not read. */
    private fun factValues(f: ProbeFacts): Map<String, String?> = linkedMapOf(
        "profileId" to f.profileId,
        "socManufacturer" to f.socManufacturer,
        "boardPlatform" to f.boardPlatform,
        "qrtrFound" to f.qrtrFound.joinToString(" "),
        "qrtrMissing" to f.qrtrMissing.joinToString(" "),
        "extBuildId" to f.extBuildId,
        "otaLogMode" to f.otaLogMode.key,
        "qdbStatus" to f.qdbStatus?.name?.lowercase(),
        "radioInterfaceVersion" to f.radioInterfaceVersion,
        "radioApis" to f.radioApis.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value.key}" },
        "simSlots" to f.simSlots?.toString(),
        "simPresent" to f.simPresent?.toString(),
    )

    /** The stored text of a fact value: cleaned and bounded, or null when the fact was not read. */
    private fun shown(value: String?): String? = value?.let { Evidence.cleanOr(it, "") }
}
