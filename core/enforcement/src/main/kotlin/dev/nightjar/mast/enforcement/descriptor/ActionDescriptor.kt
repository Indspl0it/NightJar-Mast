package dev.nightjar.mast.enforcement.descriptor

import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.dal.api.capability.CapabilityAliases
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * When a change of an action takes effect on the modem.
 */
@Serializable
enum class Applies {
    /** The change takes effect at once. */
    @SerialName("live")
    LIVE,

    /** The change takes effect only after a modem restart. */
    @SerialName("on_modem_restart")
    ON_MODEM_RESTART,

    /** Nobody has measured when the change takes effect. The app treats it as a restart. */
    @SerialName("unknown")
    UNKNOWN,
}

/**
 * The capabilities that an action needs, as the YAML writes them: lists of catalog IDs.
 *
 * @property all Every one of these must be usable.
 * @property any At least one of these must be usable. An empty list adds no condition.
 */
@Serializable
data class ActionRequires(
    val all: List<String> = emptyList(),
    val any: List<String> = emptyList(),
)

/**
 * The descriptor of one enforcement action, read from `assets/actions/<id>.yaml`.
 *
 * The file format is `assets/actions/schema.json`. The screens and the policy engine read the
 * cost, the revert and the level values from here, so a new action adds a
 * data file and no new screen code.
 *
 * @property id The descriptive name of the action in lower snake case, for example `block_2g`.
 *   It is the file name without `.yaml` and the ID of the action plug-in.
 * @property featureId The ID of the feature that the action serves.
 * @property requires The capabilities that the action needs. Only IDs from the capability catalog
 *   are allowed. Aliases are refused, because nothing at run time resolves them.
 * @property minInstallLevel The lowest install level at which the action can work.
 * @property status How far the work on the action has gone.
 * @property provenBy For an action with status `investigate`: the capability that the research
 *   result sets in the device profile. The action stays unavailable until that capability is
 *   available. Absent for every other status.
 * @property cost The cost that the user accepts when the action is on.
 * @property revert How the app undoes the action.
 * @property applies When a change takes effect on the modem.
 * @property risky True when a change can leave the phone without service.
 * @property writesEfs2 True when the action writes modem settings files. The shield sheet then
 *   shows the backup status.
 * @property levels The value of the action in each protection level.
 */
@Serializable
data class ActionDescriptor(
    val id: String,
    @SerialName("feature_id")
    val featureId: String,
    val requires: ActionRequires,
    @SerialName("min_install_level")
    val minInstallLevel: InstallLevel,
    val status: FeatureStatus,
    @SerialName("proven_by")
    val provenBy: String? = null,
    val cost: Cost,
    val revert: Revert,
    val applies: Applies,
    val risky: Boolean,
    @SerialName("writes_efs2")
    val writesEfs2: Boolean,
    val levels: Presets,
) {
    /** True when a change takes effect only after a modem restart. An unknown time counts as a restart. */
    val needsModemRestart: Boolean
        get() = applies != Applies.LIVE

    /**
     * The capability requirement with parsed IDs. Call it only on a descriptor whose [problems]
     * list is empty. An ID that does not parse is left out, so it can never satisfy anything.
     */
    val requirement: CapabilityRequirement
        get() = CapabilityRequirement(
            all = requires.all.mapNotNullTo(LinkedHashSet()) { CapabilityId.parseOrNull(it) },
            any = requires.any.mapNotNullTo(LinkedHashSet()) { CapabilityId.parseOrNull(it) },
        )

    /** The parsed [provenBy] capability, or null when there is none or it does not parse. */
    val provenByCapability: CapabilityId?
        get() = provenBy?.let { CapabilityId.parseOrNull(it) }

    /**
     * Returns the rule violations that the type system cannot catch. An empty list means the
     * descriptor is valid. Each problem names the YAML path of the field.
     *
     * The rules match `schema.json` and add the catalog checks:
     * - [id] and [featureId] are lower snake case, at most [MAX_ID_LENGTH] characters, and do not
     *   look like a requirement number.
     * - [requires] names at least one capability, at most [MAX_CAPABILITIES] in each list, each
     *   one a catalog ID, with no ID twice.
     * - [provenBy] is a catalog ID, present exactly when [status] is `investigate`.
     * - A [risky] action or an action that [writesEfs2] has a revert other than `none`.
     */
    fun problems(): List<DescriptorProblem> {
        val problems = mutableListOf<DescriptorProblem>()
        checkId("id", id, problems)
        checkId("feature_id", featureId, problems)
        checkCapabilities("requires.all", requires.all, problems)
        checkCapabilities("requires.any", requires.any, problems)
        if (requires.all.isEmpty() && requires.any.isEmpty()) {
            problems += DescriptorProblem("requires", "An action must need at least one capability.")
        }
        val inBoth = requires.all.toSet().intersect(requires.any.toSet())
        if (inBoth.isNotEmpty()) {
            problems += DescriptorProblem("requires", "These IDs are in both lists: ${inBoth.sorted().joinToString()}.")
        }
        val proven = provenBy
        if (status == FeatureStatus.INVESTIGATE) {
            if (proven == null) {
                problems += DescriptorProblem("proven_by", "An action with status investigate must name the capability that proves it.")
            } else {
                checkCapability("proven_by", proven, problems)
            }
        } else if (proven != null) {
            problems += DescriptorProblem("proven_by", "Only an action with status investigate has proven_by.")
        }
        if (risky && revert.type == RevertType.NONE) {
            problems += DescriptorProblem("revert.type", "A risky action must have a revert.")
        }
        if (writesEfs2 && revert.type == RevertType.NONE) {
            problems += DescriptorProblem("revert.type", "An action that writes modem settings files must have a revert.")
        }
        return problems
    }

    companion object {
        /** The longest action or feature ID. */
        const val MAX_ID_LENGTH: Int = 64

        /** The most capability IDs in each of `requires.all` and `requires.any`. */
        const val MAX_CAPABILITIES: Int = 32

        private fun checkId(path: String, value: String, problems: MutableList<DescriptorProblem>) {
            when {
                value.length > MAX_ID_LENGTH ->
                    problems += DescriptorProblem(path, "The ID is longer than $MAX_ID_LENGTH characters.")
                !FeatureDescriptor.ID_PATTERN.matches(value) ->
                    problems += DescriptorProblem(path, "\"$value\" is not lower snake case.")
                FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.containsMatchIn(value) ->
                    problems += DescriptorProblem(path, "\"$value\" looks like a requirement number. Use a descriptive name.")
            }
        }

        private fun checkCapabilities(path: String, values: List<String>, problems: MutableList<DescriptorProblem>) {
            if (values.size > MAX_CAPABILITIES) {
                problems += DescriptorProblem(path, "The list has more than $MAX_CAPABILITIES IDs.")
                return
            }
            values.forEachIndexed { index, value -> checkCapability("$path[$index]", value, problems) }
            val repeated = values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            if (repeated.isNotEmpty()) {
                problems += DescriptorProblem(path, "These IDs occur more than one time: ${repeated.sorted().joinToString()}.")
            }
        }

        private fun checkCapability(path: String, value: String, problems: MutableList<DescriptorProblem>) {
            val id = CapabilityId.parseOrNull(value)
            if (id != null && id in CapabilityCatalog) return
            val alias = aliasTarget(value)
            problems += DescriptorProblem(
                path,
                if (alias != null) {
                    "\"$value\" is an alias. Use the catalog ID \"${alias.value}\"."
                } else {
                    "\"$value\" is not a capability ID in the catalog."
                },
            )
        }

        // The alias table only makes the message more helpful. When it cannot be read, the ID is
        // still refused with the plain message.
        private val aliases: CapabilityAliases? by lazy {
            try {
                CapabilityAliases.load()
            } catch (e: RuntimeException) {
                null
            } catch (e: java.io.IOException) {
                null
            }
        }

        private fun aliasTarget(value: String): CapabilityId? = try {
            aliases?.resolve(value)
        } catch (e: RuntimeException) {
            null
        }
    }
}

/**
 * One problem in an action descriptor file.
 *
 * @property path The YAML path of the field, for example `requires.all[0]`, or an empty string
 *   when the problem concerns the whole file.
 * @property message What is wrong.
 */
data class DescriptorProblem(val path: String, val message: String) {
    override fun toString(): String = if (path.isEmpty()) message else "$path: $message"
}
