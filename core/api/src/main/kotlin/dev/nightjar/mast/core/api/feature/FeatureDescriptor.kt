package dev.nightjar.mast.core.api.feature

import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The data that describes one feature: a detector, an enforcement action or a platform feature.
 *
 * Each feature ships one YAML file in `assets/features/` of the module that owns it. The screens
 * build their rows, cost notes, revert notes and presets from this data, so a new feature adds a
 * data file and no new screen. The file format is `schema/feature-descriptor.schema.json`.
 *
 * @property id A descriptive name in lower snake case, for example `block_2g`. It is never a
 *   requirement or ticket number.
 * @property kind What the feature does.
 * @property category The group of the feature on the screens that list features.
 * @property title The short name of the feature.
 * @property summary One or two sentences that tell the user what the feature does.
 * @property requires The capabilities that the feature needs.
 * @property minInstallLevel The lowest install level at which the feature can work.
 * @property status How far the work on the feature has gone.
 * @property perSim True when the user sets the feature for each SIM.
 * @property cost The cost that the user accepts when the feature is on.
 * @property revert How the app restores the feature.
 * @property presets The value of the feature in each protection preset.
 * @property shield How the feature shows on the shield screen.
 * @property tiers The data-source tiers on which the feature typically works. This is information
 *   only. The capability registry decides availability.
 * @property actionIds The IDs of the enforcement action plug-ins of the feature.
 * @property analyzerIds The IDs of the analyzer plug-ins of the feature.
 * @property safetyRadioWrite True when the feature needs a capability that writes to the radio.
 * @property honestLimit What the feature cannot see or do.
 * @property falsePositive The usual harmless causes of a finding.
 * @property restartRequired True when a change takes effect only after a modem restart. The screen
 *   then offers the apply-now restart action.
 * @property researchOnly True when the feature is available only in research mode.
 * @since apiLevel 1
 */
@Serializable
public data class FeatureDescriptor(
    public val id: String,
    public val kind: FeatureKind,
    public val category: FeatureCategory,
    public val title: StringRef,
    public val summary: StringRef,
    @Serializable(with = CapabilityRequirementSerializer::class)
    public val requires: CapabilityRequirement,
    @SerialName("min_install_level")
    public val minInstallLevel: InstallLevel,
    public val status: FeatureStatus,
    @SerialName("per_sim")
    public val perSim: Boolean,
    public val cost: Cost,
    public val revert: Revert,
    public val presets: Presets,
    public val shield: Shield,
    public val tiers: Set<Tier> = emptySet(),
    @SerialName("action_ids")
    public val actionIds: List<String> = emptyList(),
    @SerialName("analyzer_ids")
    public val analyzerIds: List<String> = emptyList(),
    @SerialName("safety_radio_write")
    public val safetyRadioWrite: Boolean = false,
    @SerialName("honest_limit")
    @Serializable(with = OptionalStringRefSerializer::class)
    public val honestLimit: StringRef? = null,
    @SerialName("false_positive")
    @Serializable(with = OptionalStringRefSerializer::class)
    public val falsePositive: StringRef? = null,
    @SerialName("restart_required")
    public val restartRequired: Boolean = false,
    @SerialName("research_only")
    public val researchOnly: Boolean = false,
) {
    /**
     * Returns the rule violations that the type system cannot catch. An empty list means the
     * descriptor is valid. Each problem names the YAML path of the field.
     *
     * The rules match `feature-descriptor.schema.json`:
     * - [id] and every plug-in ID are lower snake case and do not look like a requirement number.
     * - An enforcement feature has at least one entry in [actionIds].
     * - Plug-in IDs are unique inside each list.
     * - [Shield.order] is zero or more.
     *
     * @since apiLevel 1
     */
    public fun problems(): List<FeatureDescriptorProblem> {
        val problems = mutableListOf<FeatureDescriptorProblem>()
        checkId("id", id, problems)
        actionIds.forEachIndexed { index, value -> checkId("action_ids[$index]", value, problems) }
        analyzerIds.forEachIndexed { index, value -> checkId("analyzer_ids[$index]", value, problems) }
        if (actionIds.toSet().size != actionIds.size) {
            problems += FeatureDescriptorProblem("action_ids", "Each action ID must occur only one time.")
        }
        if (analyzerIds.toSet().size != analyzerIds.size) {
            problems += FeatureDescriptorProblem("analyzer_ids", "Each analyzer ID must occur only one time.")
        }
        if (kind == FeatureKind.ENFORCEMENT && actionIds.isEmpty()) {
            problems += FeatureDescriptorProblem("action_ids", "An enforcement feature must name at least one action.")
        }
        if (shield.order < 0) {
            problems += FeatureDescriptorProblem("shield.order", "The shield order must be zero or more.")
        }
        return problems
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The pattern of a feature ID and of a plug-in ID: lower snake case.
         *
         * @since apiLevel 1
         */
        public val ID_PATTERN: Regex = Regex("^[a-z][a-z0-9]*(_[a-z0-9]+)*$")

        /**
         * IDs that start like a requirement or ticket number (a known prefix, an optional
         * underscore, then a digit). Such IDs are not allowed.
         *
         * @since apiLevel 1
         */
        public val REQUIREMENT_NUMBER_PATTERN: Regex =
            Regex("^(st|tk|ep|r|det|enf|saf|emg|pol|alr|log|res|rec|onb|dal|nfr)_?[0-9]")

        private fun checkId(path: String, value: String, problems: MutableList<FeatureDescriptorProblem>) {
            if (!ID_PATTERN.matches(value)) {
                problems += FeatureDescriptorProblem(path, "\"$value\" is not lower snake case.")
            } else if (REQUIREMENT_NUMBER_PATTERN.containsMatchIn(value)) {
                problems += FeatureDescriptorProblem(
                    path,
                    "\"$value\" looks like a requirement number. Use a descriptive name.",
                )
            }
        }
    }
}

/**
 * The cost that the user accepts when a feature is on.
 *
 * @property text The note that tells the user the cost.
 * @property impact The type of cost.
 * @since apiLevel 1
 */
@Serializable
public data class Cost(
    public val text: StringRef,
    public val impact: CostImpact,
)

/**
 * How the app restores a feature.
 *
 * @property type The restore method.
 * @property text The note that tells the user how the feature is restored.
 * @since apiLevel 1
 */
@Serializable
public data class Revert(
    public val type: RevertType,
    public val text: StringRef,
)

/**
 * The value of a feature in each protection preset.
 *
 * @property watch The value in the Watch preset.
 * @property guard The value in the Guard preset.
 * @property lockdown The value in the Lockdown preset.
 * @since apiLevel 1
 */
@Serializable
public data class Presets(
    public val watch: PresetValue,
    public val guard: PresetValue,
    public val lockdown: PresetValue,
)

/**
 * How a feature shows on the shield screen.
 *
 * @property visible True when the feature has a row on the shield screen.
 * @property group The section of the row.
 * @property order The position of the row in its section. A lower value comes first.
 * @since apiLevel 1
 */
@Serializable
public data class Shield(
    public val visible: Boolean,
    public val group: ShieldGroup,
    public val order: Int,
)

/**
 * One rule violation in a feature descriptor.
 *
 * @property path The YAML path of the field, for example `action_ids` or `shield.order`.
 * @property message What is wrong.
 * @since apiLevel 1
 */
public data class FeatureDescriptorProblem(
    public val path: String,
    public val message: String,
)
