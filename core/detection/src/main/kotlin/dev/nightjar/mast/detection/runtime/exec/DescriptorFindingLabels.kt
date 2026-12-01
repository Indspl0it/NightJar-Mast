package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.IncidentType

/**
 * The verdict-model names of the findings of declarative analyzers.
 *
 * - The signal key is `<analyzer>.<reason>`, so each reason counts as its own signal.
 * - The phenomenon is `<analyzer>.<reason>`, except for a move to 2G or 3G that another analyzer
 *   also reports: those share the phenomenon of the network type drop, so one move counts once.
 * - The tags come from the incident type of the reason. A forced 2G reason has the `downgrade` tag,
 *   which is the scope of the "2G is normal here" gate and the tag that the second SIM witness
 *   matches on. Every other reason has the key of its incident type as its tag.
 *
 * An analyzer or a reason that the descriptors do not know gets the names made from the IDs, with
 * no tags. The table has no state after it is built and is safe to call from many threads.
 */
class DescriptorFindingLabels(descriptors: Collection<AnalyzerDescriptor>) : FindingLabels {
    private val byId: Map<String, AnalyzerDescriptor> = descriptors.associateBy { it.id }

    override fun labelFor(analyzerId: String, reason: String): FindingLabel? {
        val descriptor = byId[analyzerId] ?: return null
        val type = descriptor.incidentTypeFor(reason) ?: return null
        val name = "$analyzerId.$reason"
        val phenomenon = SHARED_PHENOMENA[name] ?: name
        return FindingLabel(signalKey = name, phenomenon = phenomenon, tags = tagsOf(type))
    }

    companion object {
        /** The tag of a move to a lower network type. The verdict engine reads the same name. */
        const val DOWNGRADE_TAG: String = "downgrade"

        /** The phenomenon of a move to 2G, shared with the network type drop analyzer. */
        const val PHENOMENON_TO_GERAN: String = "downgrade.to_geran"

        /** The phenomenon of a move to 3G, shared with the network type drop analyzer. */
        const val PHENOMENON_TO_UTRAN: String = "downgrade.to_utran"

        /** Reasons that describe the same move as another analyzer, by `<analyzer>.<reason>`. */
        val SHARED_PHENOMENA: Map<String, String> = mapOf(
            "presecurity_redirect.release_to_2g_before_security" to PHENOMENON_TO_GERAN,
            "presecurity_redirect.moved_to_2g_before_security" to PHENOMENON_TO_GERAN,
            "presecurity_redirect.release_to_3g_before_security" to PHENOMENON_TO_UTRAN,
        )

        /** The behaviour tags of a reason with incident type [type]. */
        fun tagsOf(type: IncidentType): List<String> = when (type) {
            IncidentType.FORCED_2G -> listOf(DOWNGRADE_TAG)
            IncidentType.INFO_ONLY -> emptyList()
            else -> listOf(type.key)
        }
    }
}
