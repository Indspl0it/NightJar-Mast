package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.baseline.stats.SavedBin
import dev.nightjar.mast.dal.api.model.Plmn

/** Maps between the saved bins of the statistics and the rows of the store. Nothing here throws. */
internal object BinRows {

    /** Returns the stored row of [saved], saved at [nowMs]. */
    fun toStored(saved: SavedBin, info: LearningInfo, nowMs: Long): StoredBin = StoredBin(
        iccidHash = saved.key.iccidHash,
        plmn = saved.key.operatorPlmn.toString(),
        metric = saved.key.metric.key,
        areaKey = saved.key.clusterKey ?: "",
        bin = saved.bin,
        stats = saved.data,
        learningState = if (info.learning) StoredBin.LEARNING else StoredBin.READY,
        learningDays = info.days,
        updatedMs = nowMs,
    )

    /**
     * Returns the saved bin of [row], or null when a field of the key is not valid. The bin number
     * and the encoded data are checked when the statistics restore the bin.
     */
    fun toSaved(row: StoredBin): SavedBin? {
        val key = keyOf(row.iccidHash, row.plmn, row.metric, row.areaKey.ifEmpty { null }) ?: return null
        return SavedBin(key, row.bin, row.stats)
    }

    /** Returns the key of these text fields, or null when one of them is not valid. */
    fun keyOf(iccidHash: String, plmnText: String, metricText: String, clusterKey: String?): BaselineKey? {
        val plmn = parsePlmn(plmnText) ?: return null
        val metric = MetricId.parse(metricText) ?: return null
        return try {
            BaselineKey(iccidHash, plmn, metric, clusterKey)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Parses MCC-MNC text such as "001-01". Returns null when the text is not valid. */
    fun parsePlmn(text: String): Plmn? {
        val dash = text.indexOf('-')
        if (dash < 0 || text.indexOf('-', dash + 1) >= 0) return null
        return try {
            Plmn(text.substring(0, dash), text.substring(dash + 1))
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
