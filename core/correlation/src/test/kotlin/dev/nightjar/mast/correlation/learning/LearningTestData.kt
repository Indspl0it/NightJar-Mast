package dev.nightjar.mast.correlation.learning

import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.dal.api.plugin.SimSlot

internal const val HOME_PLMN: String = "001-01"
internal const val OTHER_PLMN: String = "001-02"
internal const val RATE: String = "rejects_per_hour"
internal const val IDENTITY: String = "identity_exposure_per_connection"
/** The days a metric needs: the same 3 distinct days as the area learning. */
internal const val REQUIRED_DAYS: Int = LearningConfig.DEFAULT_DAYS_REQUIRED
internal const val DAY_MS: Long = 86_400_000L
internal const val START_MS: Long = 1_700_000_000_000L

/** A baseline snapshot with synthetic values only. */
internal fun snapshot(
    sim: SimSlot,
    metric: String = RATE,
    days: Int,
    state: String = if (days >= REQUIRED_DAYS) "ready" else "learning",
    plmn: String = HOME_PLMN,
    updatedMs: Long = START_MS + days * DAY_MS,
): BaselineSnapshot = BaselineSnapshot(
    sim = sim,
    plmn = plmn,
    metric = metric,
    stats = mapOf("n" to days.toDouble()),
    learningState = state,
    learningDays = days,
    updatedMs = updatedMs,
)

/** A tracker that always shows [RATE], so a SIM with no data still lists it as learning. */
internal fun trackerWithRate(): LearningTracker = LearningTracker(LearningConfig(alwaysShown = setOf(RATE)))
