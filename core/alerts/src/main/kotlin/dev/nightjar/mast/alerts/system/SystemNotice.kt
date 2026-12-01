package dev.nightjar.mast.alerts.system

import android.net.Uri
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * A notification that is not about an incident. Other modules post these through
 * [SystemNotices], so that channels, words and taps stay the same everywhere.
 *
 * Times are wall-clock milliseconds since the Unix epoch.
 */
sealed interface SystemNotice {
    /** The key that [SystemNotices.cancel] takes for this notice. */
    val key: NoticeKey

    /**
     * Lockdown is on.
     *
     * @property sims The SIM slots in lockdown. Empty means all SIMs. [SimSlot.DEVICE] is refused.
     * @property endsAt When lockdown ends by itself, or null when it lasts until the user stops it.
     */
    data class LockdownActive(val sims: Set<SimSlot>, val endsAt: Long?) : SystemNotice {
        init {
            require(sims.none { it.isDevice }) { "Lockdown applies to SIM slots, not to the device." }
            require(endsAt == null || endsAt >= 0L) { "The lockdown end cannot be before the epoch." }
        }

        override val key: NoticeKey get() = NoticeKey.Lockdown
    }

    /** The notification of the monitoring foreground service. */
    data object MonitoringService : SystemNotice {
        override val key: NoticeKey get() = NoticeKey.Monitoring
    }

    /**
     * A part of NightJar that must run reports a fault (for example, the store cannot open).
     *
     * Post it only on proof of a fault. A part that this phone does not have, data that this
     * phone does not show (such as encrypted modem logs), or a source with no data yet is not a
     * fault and never gives this notice.
     *
     * @property reasonKey A stable key of the reason, for the Health screen. It is never shown.
     */
    data class HealthDegraded(val reasonKey: String) : SystemNotice {
        init {
            require(isValidId(reasonKey)) { "A reason key must be 1 to $MAX_ID_LENGTH characters from a-z, 0-9, '_', '.' and '-'." }
        }

        override val key: NoticeKey get() = NoticeKey.Health

        companion object {
            /**
             * The reason key of a lost store key: the stored data cannot be read on this phone. Its
             * notice names the one way on, "start fresh" on the Health screen.
             */
            const val REASON_STORE_KEY_LOST: String = "store_key_lost"
        }
    }

    /**
     * A research tool runs.
     *
     * @property kind The tool.
     */
    data class ResearchActive(val kind: ResearchKind) : SystemNotice {
        override val key: NoticeKey get() = NoticeKey.Research(kind)
    }

    /**
     * An export finished while the app was in the background.
     *
     * @property exportId The row ID of the export.
     * @property shareUri The content URI of the export file. The tap shares it with read access.
     * @property mimeType The MIME type of the file.
     */
    data class ExportReady(val exportId: Long, val shareUri: Uri, val mimeType: String) : SystemNotice {
        init {
            require(exportId > 0L) { "An export ID must be positive: $exportId" }
            require(shareUri.scheme == "content") { "An export is shared only through a content URI." }
            require(mimeType.length in 3..MAX_MIME_LENGTH && mimeType.count { it == '/' } == 1) {
                "The MIME type must have the form type/subtype."
            }
        }

        override val key: NoticeKey get() = NoticeKey.Export(exportId)
    }

    /**
     * A change failed. The notice reports it and opens Protect. It offers no retry: the user starts
     * the change again from Protect.
     *
     * There is one notice per feature and SIM slot: a second failure of the same change replaces it.
     *
     * @property featureId The ID of the feature whose change failed, for example `block_2g`.
     * @property sims The SIM slots of the change. Empty or [SimSlot.DEVICE] means the whole phone.
     */
    data class ChangeFailed(val featureId: String, val sims: Set<SimSlot>) : SystemNotice {
        init {
            require(isValidId(featureId)) { "A feature ID must be 1 to $MAX_ID_LENGTH characters from a-z, 0-9, '_', '.' and '-'." }
        }

        /** The fixed words of the change. */
        val change: FailedChange get() = FailedChange.of(featureId)

        override val key: NoticeKey get() = NoticeKey.ChangeFailed(featureId, NoticeKey.ChangeFailed.slotOf(sims))
    }
}

private const val MAX_ID_LENGTH = 64
private const val MAX_MIME_LENGTH = 127

private fun isValidId(id: String): Boolean =
    id.length in 1..MAX_ID_LENGTH &&
        id.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }

/** A research tool that can run in the background. */
enum class ResearchKind {
    /** A modem log capture records data. */
    CAPTURE,

    /** A custom modem log mask is active. */
    LOG_MASK,
}

/** The key of one posted system notice. */
sealed interface NoticeKey {
    /** The lockdown notice. There is one at most. */
    data object Lockdown : NoticeKey

    /** The monitoring service notice. */
    data object Monitoring : NoticeKey

    /** The notice of a part with a fault. There is one at most. */
    data object Health : NoticeKey

    /** The notice of one research tool. */
    data class Research(val kind: ResearchKind) : NoticeKey

    /** The notice of one export. */
    data class Export(val exportId: Long) : NoticeKey

    /**
     * The notice of one failed change. There is one at most per feature and SIM slot.
     *
     * @property featureId The ID of the feature whose change failed.
     * @property slot The SIM slot (0 up to [ChangeFailed.MAX_SLOT]), or [ChangeFailed.ALL_SLOT] for both SIMs
     *   or the whole phone.
     */
    data class ChangeFailed(val featureId: String, val slot: Int) : NoticeKey {
        init {
            require(slot in 0..ALL_SLOT) { "A change notice slot is 0 to $ALL_SLOT: $slot" }
        }

        companion object {
            /** The highest SIM slot that has a notice of its own. */
            const val MAX_SLOT: Int = 7

            /** The slot of a change that names both SIMs or the whole phone. */
            const val ALL_SLOT: Int = 8

            /** The slot of [sims]: the one SIM, or [ALL_SLOT]. A larger slot than [MAX_SLOT] uses [ALL_SLOT]. */
            fun slotOf(sims: Set<SimSlot>): Int {
                val one = sims.singleOrNull() ?: return ALL_SLOT
                return if (one.isDevice || one.index !in 0..MAX_SLOT) ALL_SLOT else one.index
            }
        }
    }
}

/** The monitoring word of the service notification. The words are the glossary terms. */
enum class MonitoringWord(val text: Int) {
    LIVE(R.string.system_monitoring_live),
    LIMITED(R.string.system_monitoring_limited),
    NOT_WATCHING(R.string.system_monitoring_not_watching),
    STARTING(R.string.system_monitoring_starting),
    ;

    companion object {
        /** The glossary word of [state]: Degraded reads "Limited", Blind reads "Not monitored". */
        fun of(state: MonitoringState): MonitoringWord = when (state) {
            MonitoringState.STARTING -> STARTING
            MonitoringState.LIVE -> LIVE
            MonitoringState.DEGRADED -> LIMITED
            MonitoringState.BLIND -> NOT_WATCHING
        }
    }
}

/** The protection level word of the service notification. */
enum class LevelWord(val text: Int) {
    WATCH(R.string.system_level_watch),
    GUARD(R.string.system_level_guard),
    LOCKDOWN(R.string.system_level_lockdown),
    ;

    companion object {
        /** The word of [level]. */
        fun of(level: Level): LevelWord = when (level) {
            Level.WATCH -> WATCH
            Level.GUARD -> GUARD
            Level.LOCKDOWN -> LOCKDOWN
        }
    }
}

/**
 * The fixed words of a failed change. A feature without words of its own uses [OTHER]: the notice then
 * names the feature by its title.
 *
 * @property featureId The feature that has these words, or null for [OTHER].
 */
enum class FailedChange(val featureId: String?) {
    /** Block 2G. */
    BLOCK_2G("block_2g"),

    /** Require encryption. */
    REQUIRE_ENCRYPTION("require_encryption"),

    /** Do not answer network location requests. */
    LIMIT_LOCATION_REQUESTS("lpp_gating"),

    /** Avoid a cell that the user marked untrusted. */
    MARK_UNTRUSTED("avoid_suspect_cell"),

    /** Any other change. */
    OTHER(null),
    ;

    companion object {
        /** The words of [featureId], or [OTHER] when the feature has none of its own. */
        fun of(featureId: String): FailedChange = entries.firstOrNull { it.featureId == featureId } ?: OTHER
    }
}
