package dev.nightjar.mast.dal.registry.resolve

import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.MergeReport
import dev.nightjar.mast.dal.registry.capability.PluginRejected

/**
 * The plug-ins of one kind after the API level check.
 *
 * @property accepted The plug-ins whose API range contains the core API level, sorted by name and
 *   then by version, highest first.
 * @property rejected The refused plug-ins, at most [CapabilityMerger.MAX_RECORDED] of them.
 * @property droppedCount The number of refused plug-ins that [rejected] does not show.
 */
data class CompatibilityResult<T : Plugin>(
    val accepted: List<T>,
    val rejected: List<PluginRejected>,
    val droppedCount: Int,
)

/**
 * The refused plug-ins of every kind, for the Health screen.
 *
 * @property rejected At most [CapabilityMerger.MAX_RECORDED] refused plug-ins, sorted by name.
 * @property droppedCount The number of refused plug-ins that [rejected] does not show.
 */
data class RejectedPlugins(val rejected: List<PluginRejected>, val droppedCount: Int)

/**
 * The API level check for plug-ins that the capability merge does not see, for example analyzer
 * packs, actions and triggers. Backends and OEM extensions get the same check inside the
 * capability merge, which also keeps their capabilities out of the map.
 */
object PluginCompatibility {
    /** True when the API range of [meta] contains [coreApiLevel]. An empty range never does. */
    fun isCompatible(meta: PluginMeta, coreApiLevel: Int = CORE_API_LEVEL): Boolean = coreApiLevel in meta.apiLevels

    /** Splits [plugins] into accepted and refused ones. The result does not depend on the input order. */
    fun <T : Plugin> filter(plugins: Collection<T>, coreApiLevel: Int = CORE_API_LEVEL): CompatibilityResult<T> {
        val sorted = plugins.sortedWith(compareBy<T> { it.meta.id }.thenByDescending { it.meta.version })
        val accepted = ArrayList<T>()
        val rejected = ArrayList<PluginRejected>()
        var dropped = 0
        for (plugin in sorted) {
            val meta = plugin.meta
            if (isCompatible(meta, coreApiLevel)) {
                accepted += plugin
            } else if (rejected.size < CapabilityMerger.MAX_RECORDED) {
                rejected += PluginRejected(meta.id, meta.version, meta.apiLevels, coreApiLevel)
            } else {
                dropped = saturatingAdd(dropped, 1)
            }
        }
        return CompatibilityResult(accepted, rejected, dropped)
    }

    /**
     * Joins the refused plug-ins of the capability merge [report] and of [others] into one bounded
     * list for the Health screen. Entries that are equal in two sources are shown one time.
     */
    fun healthReport(report: MergeReport, others: List<CompatibilityResult<*>>): RejectedPlugins {
        val all = (report.rejectedPlugins + others.flatMap { it.rejected })
            .distinct()
            .sortedWith(compareBy<PluginRejected> { it.id }.thenByDescending { it.version })
        val shown = all.take(CapabilityMerger.MAX_RECORDED)
        // The merge report counts refused plug-ins and ignored inputs together in one number, so
        // only the drops of [others] and of this list are counted here.
        var dropped = all.size - shown.size
        others.forEach { dropped = saturatingAdd(dropped, it.droppedCount) }
        return RejectedPlugins(shown, dropped)
    }

    private fun saturatingAdd(a: Int, b: Int): Int {
        val sum = a.toLong() + b.toLong()
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }
}
