package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.feature.CapabilityRequirementSerializer
import dev.nightjar.mast.core.api.feature.OptionalStringRefSerializer
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.finding.ReasonStrings
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.defaultSignalClass
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * The data that describes one analyzer: what it reads, what it needs and what it reports.
 *
 * Each analyzer ships one YAML file in `assets/analyzers/` of the module that owns it. The file
 * format is `schema/analyzer-descriptor.schema.json`. Analyzer config files are a different format
 * ([AnalyzerConfigHeader]) and live in `assets/analyzer-config/`.
 *
 * @property id A descriptive name in lower snake case, for example `identity_request`. It is never
 *   a requirement or ticket number.
 * @property version The analyzer version, 1 or more. [changelog] has an entry for it.
 * @property featureId The ID of the feature descriptor that owns the analyzer.
 * @property kind How the analyzer finds its signal.
 * @property requires The capabilities that the analyzer cannot run without.
 * @property consumes The event types that the analyzer reads, by their contract body name (see
 *   [EventTypeNames]). Each name must belong to an [EventType]. [consumedEventTypes] gives the
 *   types.
 * @property minConfidence The lowest event confidence that the analyzer accepts.
 * @property defaultEnabled True when the analyzer is on before the user changes anything.
 * @property severityOut Every severity that the analyzer can give a finding.
 * @property signals One entry for each reason, with its raw severity, signal class and incident
 *   type. Each key occurs one time. Every emit reason in the file has an entry, unless the file
 *   gives the shorthand pair. A reason without an entry uses [signalClass] and [incidentType],
 *   and then the default of its severity. A Kotlin analyzer without signals must give the
 *   shorthand pair.
 * @property tiers The data-source tiers on which the analyzer typically works. This is
 *   information only. The capability registry decides availability.
 * @property gates The context gates that apply to the findings.
 * @property strings The string resources of the analyzer.
 * @property sources The research and standards that the analyzer is based on.
 * @property changelog One entry for each version.
 * @property optional Capabilities that only add detail or give an alternative input. When one is
 *   missing, the analyzer shows as partly available.
 * @property unavailable The reason text for each state in which the analyzer cannot run.
 * @property minInstallLevel The lowest install level at which the analyzer can work, when it is
 *   higher than the level that [requires] gives.
 * @property fpNote The note about usual harmless causes of a finding.
 * @property signalClass Shorthand: the signal class of every reason that has no entry in [signals].
 *   It comes together with [incidentType].
 * @property incidentType Shorthand: the incident type of every reason that has no entry in
 *   [signals]. It comes together with [signalClass].
 * @property implementation `kotlin:` and the fully qualified class name of a Kotlin analyzer. Absent
 *   for an analyzer that the runtime builds from this data alone.
 * @property budgetMs The processing time budget for one batch of events, in milliseconds.
 * @property states Sequence kind only: the state names. The first one is the start state.
 * @property transitions Sequence kind only: the transitions between states.
 * @property metric Rate kind only: the metric that the analyzer counts.
 * @property baseline Rate kind only: the ID of the baseline that gives the expected rate.
 * @property test Rate kind only: the statistical test.
 * @property threshold Rate kind only: the test threshold. See [RateTest] for its range.
 * @property predicate Signature kind only: the guard expression that makes a finding when true.
 * @property emit Rate and signature kinds only: the finding that the analyzer makes.
 * @property quietDuringEmergencyCall True when the analyzer makes no finding while an emergency
 *   call is active. The shared runner applies it from the call context, so no analyzer reads the
 *   call state itself.
 * @since apiLevel 1
 */
@Serializable
public data class AnalyzerDescriptor(
    public val id: String,
    public val version: Int,
    @SerialName("feature_id")
    public val featureId: String,
    public val kind: AnalyzerKind,
    @Serializable(with = CapabilityRequirementSerializer::class)
    public val requires: CapabilityRequirement,
    public val consumes: List<String>,
    @SerialName("min_confidence")
    public val minConfidence: MinConfidence,
    @SerialName("default_enabled")
    public val defaultEnabled: Boolean,
    @SerialName("severity_out")
    public val severityOut: List<RawSeverity>,
    public val gates: List<GateId>,
    public val strings: AnalyzerStrings,
    public val sources: List<SourceRef>,
    public val changelog: List<ChangelogEntry>,
    public val signals: List<SignalMapping> = emptyList(),
    public val tiers: Set<Tier> = emptySet(),
    public val optional: List<@Serializable(with = CapabilityIdSerializer::class) CapabilityId> = emptyList(),
    public val unavailable: List<UnavailableReason> = emptyList(),
    @SerialName("min_install_level")
    @Serializable(with = OptionalInstallLevelSerializer::class)
    public val minInstallLevel: InstallLevel? = null,
    @SerialName("fp_note")
    @Serializable(with = OptionalStringRefSerializer::class)
    public val fpNote: StringRef? = null,
    @SerialName("signal_class")
    @Serializable(with = OptionalSignalClassSerializer::class)
    public val signalClass: SignalClass? = null,
    @SerialName("incident_type")
    @Serializable(with = OptionalIncidentTypeSerializer::class)
    public val incidentType: IncidentType? = null,
    @Serializable(with = OptionalStringSerializer::class)
    public val implementation: String? = null,
    @SerialName("budget_ms")
    public val budgetMs: Int = DEFAULT_BUDGET_MS,
    public val states: List<String> = emptyList(),
    public val transitions: List<Transition> = emptyList(),
    @Serializable(with = OptionalStringSerializer::class)
    public val metric: String? = null,
    @Serializable(with = OptionalStringSerializer::class)
    public val baseline: String? = null,
    @Serializable(with = OptionalRateTestSerializer::class)
    public val test: RateTest? = null,
    @Serializable(with = OptionalDoubleSerializer::class)
    public val threshold: Double? = null,
    @Serializable(with = OptionalStringSerializer::class)
    public val predicate: String? = null,
    @Serializable(with = OptionalEmitSerializer::class)
    public val emit: Emit? = null,
    @SerialName("quiet_during_emergency_call")
    public val quietDuringEmergencyCall: Boolean = false,
) {
    /**
     * The event types of [consumes], in order. A name that is not a known event type is left out.
     * [problems] reports such a name.
     *
     * @since apiLevel 1
     */
    public val consumedEventTypes: List<EventType>
        get() = consumes.mapNotNull { EventTypeNames.typeOf(it) }

    /**
     * The rate settings of a rate analyzer, or null when one of them is absent.
     *
     * @since apiLevel 1
     */
    public val rateSpec: RateSpec?
        get() {
            val rateMetric = metric ?: return null
            val rateBaseline = baseline ?: return null
            val rateTest = test ?: return null
            val rateThreshold = threshold ?: return null
            return RateSpec(rateMetric, rateBaseline, rateTest, rateThreshold)
        }

    /**
     * The Kotlin class name of the analyzer, without the `kotlin:` prefix, or null when
     * [implementation] is absent.
     *
     * @since apiLevel 1
     */
    public val kotlinClassName: String?
        get() = implementation?.removePrefix(KOTLIN_PREFIX)

    /**
     * Returns the [signals] entry with the key [reason], or null when there is none.
     *
     * @since apiLevel 1
     */
    public fun signalFor(reason: String): SignalMapping? = signals.firstOrNull { it.key == reason }

    /**
     * Returns the signal class of a finding with [reason] and [severity]: the class of the
     * [signals] entry of the reason (or the default of its raw severity when the entry gives no
     * class), else the shorthand [signalClass], else the default of [severity]
     * (high is strong, low is medium, info is weak).
     *
     * @since apiLevel 1
     */
    public fun signalClassFor(reason: String, severity: RawSeverity): SignalClass =
        signalFor(reason)?.resolvedClass ?: signalClass ?: defaultSignalClass(severity)

    /**
     * Returns the incident type of a finding with [reason]: the [signals] entry of the reason,
     * else the shorthand [incidentType], else null.
     *
     * Null can happen only at run time, for a reason that a Kotlin analyzer emits without a
     * signals entry or shorthand pair. The runtime then drops the finding and counts the drop. It
     * never throws.
     *
     * @since apiLevel 1
     */
    public fun incidentTypeFor(reason: String): IncidentType? = signalFor(reason)?.incidentType ?: incidentType

    /**
     * Returns the context gates for a finding with [reason]: the gates of the [signals] entry of
     * the reason when it lists them (also when that list is empty), else the descriptor-wide
     * [gates].
     *
     * @since apiLevel 1
     */
    public fun gatesFor(reason: String): List<GateId> = signalFor(reason)?.gates ?: gates

    /**
     * Returns true when a finding with [reason] must be left out while an emergency call is
     * active: the [signals] entry of the reason when it gives a value, else the descriptor-wide
     * [quietDuringEmergencyCall].
     *
     * @since apiLevel 1
     */
    public fun quietDuringEmergencyCallFor(reason: String): Boolean =
        signalFor(reason)?.quietDuringEmergencyCall ?: quietDuringEmergencyCall

    /**
     * Returns true when a finding with [reason] is expected while any call (an ordinary call or an
     * emergency call) is active, so it is left out. Only the [signals] entry of the reason can say
     * so. The default is false.
     *
     * @since apiLevel 1
     */
    public fun quietDuringCallFor(reason: String): Boolean = signalFor(reason)?.quietDuringCall ?: false

    /**
     * The title and summary of each reason that has its own strings, keyed by reason. A reason
     * that is not in the map uses the analyzer [strings].
     *
     * @since apiLevel 1
     */
    public val reasonStrings: Map<String, ReasonStrings>
        get() = signals.mapNotNull { signal -> signal.strings?.let { signal.key to it } }.toMap()

    /**
     * Returns the rule violations that the type system cannot catch. An empty list means the
     * descriptor is valid. Each problem names the YAML path of the field. The rules match
     * `analyzer-descriptor.schema.json`. They also parse every guard expression and check the
     * cross-references that the schema cannot express: transition states and event types, emit
     * severity leaves, unique signals keys, signals entries that no emit uses, an incident type for
     * every emit in the file, the shorthand pair of a Kotlin analyzer without signals, unique
     * changelog versions and the changelog entry of the current version.
     *
     * @since apiLevel 1
     */
    public fun problems(): List<AnalyzerDescriptorProblem> = AnalyzerDescriptorRules.check(this) + reasonProblems()

    /**
     * The rule for the per-reason gates: each gate occurs at most one time in a signals entry.
     */
    private fun reasonProblems(): List<AnalyzerDescriptorProblem> {
        val found = mutableListOf<AnalyzerDescriptorProblem>()
        signals.forEachIndexed { i, signal ->
            val ids = signal.gates.orEmpty().map { it.id }
            ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach { id ->
                found += AnalyzerDescriptorProblem("signals[$i].gates", "\"$id\" occurs more than one time.")
            }
        }
        return found
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The processing time budget for one batch when the descriptor gives none, in milliseconds.
         *
         * @since apiLevel 1
         */
        public const val DEFAULT_BUDGET_MS: Int = 2

        /**
         * The largest processing time budget for one batch, in milliseconds.
         *
         * @since apiLevel 1
         */
        public const val MAX_BUDGET_MS: Int = 100

        /**
         * The prefix of [implementation].
         *
         * @since apiLevel 1
         */
        public const val KOTLIN_PREFIX: String = "kotlin:"

        /**
         * The pattern of [implementation]: the prefix, then a fully qualified class name with a
         * lower-case package and an upper-case class name.
         *
         * @since apiLevel 1
         */
        public val IMPLEMENTATION_PATTERN: Regex =
            Regex("^kotlin:[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*(\\.[A-Z][A-Za-z0-9_]*)+$")

        /**
         * The pattern of a reason, a state, a metric and a baseline ID: lower snake case.
         *
         * @since apiLevel 1
         */
        public val NAME_PATTERN: Regex = Regex("^[a-z][a-z0-9_]*$")

        /**
         * The pattern of a source URL. Only HTTPS links are allowed.
         *
         * @since apiLevel 1
         */
        public val URL_PATTERN: Regex = Regex("^https://[^\\s]+$")
    }
}

/**
 * The string resources of an analyzer. Each value is a reference into the strings file of the
 * owning module.
 *
 * @property title The short name of the finding.
 * @property summary One or two sentences that tell the user what the finding means.
 * @property innocentCauses The usual harmless causes, in the order to show.
 * @property whatToDo The steps the user can do, in order.
 * @property learnMore A longer explanation.
 * @since apiLevel 1
 */
@Serializable
public data class AnalyzerStrings(
    public val title: StringRef,
    public val summary: StringRef,
    public val innocentCauses: List<StringRef> = emptyList(),
    public val whatToDo: List<StringRef> = emptyList(),
    @Serializable(with = OptionalStringRefSerializer::class)
    public val learnMore: StringRef? = null,
)

/**
 * One transition of a sequence analyzer. The YAML keys are `from`, `on`, `if`, `after`, `emit`
 * and `to`. The descriptor reader follows YAML 1.2, so the key `on` is a string.
 *
 * A transition has [event], [after] or both. With [event] only, the transition happens when that
 * event arrives in the [from] state. With [after] only, it happens when the wait in the [from]
 * state is over. With both, the event must arrive after the wait.
 *
 * @property from The state before the transition.
 * @property event The event type that starts the transition. It is in `consumes`. The YAML key
 *   is `on`.
 * @property guard A guard expression. The transition happens only when it is true. Absent means
 *   always. The YAML key is `if`.
 * @property after The wait in the [from] state: a number of events or a duration.
 * @property emit The finding that the transition makes. Absent means none.
 * @property to The state after the transition.
 * @since apiLevel 1
 */
@Serializable
public data class Transition(
    public val from: String,
    @SerialName("on")
    @Serializable(with = OptionalStringSerializer::class)
    public val event: String? = null,
    @SerialName("if")
    @Serializable(with = OptionalStringSerializer::class)
    public val guard: String? = null,
    @Serializable(with = OptionalAfterSerializer::class)
    public val after: After? = null,
    @Serializable(with = OptionalEmitSerializer::class)
    public val emit: Emit? = null,
    public val to: String,
)

/**
 * A finding that an analyzer makes.
 *
 * @property reason The reason in lower snake case. It is the key into `signals`.
 * @property severity The raw severity: a fixed value, or a guard expression whose every result is
 *   `HIGH`, `LOW` or `INFO`. Every possible value is in `severity_out`.
 * @since apiLevel 1
 */
@Serializable
public data class Emit(
    public val reason: String,
    public val severity: EmitSeverity,
) {
    /**
     * Makes an emit with the fixed [severity].
     *
     * @since apiLevel 1
     */
    public constructor(reason: String, severity: RawSeverity) : this(reason, EmitSeverity.Fixed(severity))
}

/**
 * The signal data of one reason.
 *
 * @property key The reason in lower snake case. Each key occurs one time in `signals`.
 * @property raw The raw severity of the reason.
 * @property signalClass How much the finding counts towards a verdict. The YAML key is `class`.
 *   Absent means the default of [raw].
 * @property incidentType The incident type of the finding.
 * @property baselineRate True when the reason reports a rate compared with a learned baseline.
 * @property gates The context gates for the findings of this reason. When present, this list
 *   replaces the descriptor-wide gates for this reason, and an empty list means no gates. Absent
 *   (null) means the descriptor-wide gates apply. [AnalyzerDescriptor.gatesFor] resolves it.
 * @property strings The title and summary of the findings of this reason, or null when the
 *   reason uses the analyzer strings.
 * @property quietDuringEmergencyCall When present, it replaces the descriptor-wide
 *   [AnalyzerDescriptor.quietDuringEmergencyCall] for this reason. Absent (null) means the
 *   descriptor-wide value applies. [AnalyzerDescriptor.quietDuringEmergencyCallFor] resolves it.
 * @property quietDuringCall True when the finding of this reason is expected while any call is
 *   active, for example a move from 5G standalone to LTE that a voice call makes on a phone with
 *   no voice over 5G. The runner leaves such a finding out while the call context is a call or an
 *   emergency call. The move after the call ends is judged as usual.
 *   [AnalyzerDescriptor.quietDuringCallFor] resolves it.
 * @since apiLevel 1
 */
@Serializable
public data class SignalMapping(
    public val key: String,
    public val raw: RawSeverity,
    @SerialName("class")
    @Serializable(with = OptionalSignalClassSerializer::class)
    public val signalClass: SignalClass? = null,
    @SerialName("incident_type")
    public val incidentType: IncidentType,
    @SerialName("baseline_rate")
    public val baselineRate: Boolean = false,
    @Serializable(with = OptionalGateListSerializer::class)
    public val gates: List<GateId>? = null,
    @Serializable(with = OptionalReasonStringsSerializer::class)
    public val strings: ReasonStrings? = null,
    @SerialName("quiet_during_emergency_call")
    public val quietDuringEmergencyCall: Boolean? = null,
    @SerialName("quiet_during_call")
    public val quietDuringCall: Boolean = false,
) {
    /**
     * The signal class: [signalClass], or the default of [raw] when it is absent.
     *
     * @since apiLevel 1
     */
    public val resolvedClass: SignalClass
        get() = signalClass ?: defaultSignalClass(raw)
}

/**
 * The settings of a rate analyzer. The YAML has them as top-level fields.
 *
 * @property metric The metric that the analyzer counts.
 * @property baseline The ID of the baseline that gives the expected rate.
 * @property test The statistical test.
 * @property threshold The test threshold.
 * @since apiLevel 1
 */
public data class RateSpec(
    public val metric: String,
    public val baseline: String,
    public val test: RateTest,
    public val threshold: Double,
)

/**
 * One version of an analyzer.
 *
 * @property version The version number.
 * @property date The release date as `YYYY-MM-DD`.
 * @property change What changed, for maintainers. It is not shown to users.
 * @since apiLevel 1
 */
@Serializable
public data class ChangelogEntry(
    public val version: Int,
    public val date: String,
    public val change: String,
)

/**
 * A research or standards source of an analyzer. It is not shown to users and never fetched.
 *
 * @property ref The citation, for example a standard and its clause.
 * @property url An HTTPS link to the source.
 * @since apiLevel 1
 */
@Serializable
public data class SourceRef(
    public val ref: String,
    @Serializable(with = OptionalStringSerializer::class)
    public val url: String? = null,
)

/**
 * The reason text for one state in which an analyzer cannot run.
 *
 * @property state The state.
 * @property reason The reason text.
 * @since apiLevel 1
 */
@Serializable
public data class UnavailableReason(
    public val state: UnavailableState,
    public val reason: StringRef,
)

/**
 * One rule violation in an analyzer descriptor or an analyzer config file.
 *
 * @property path The YAML path of the field, for example `transitions[0].guard`.
 * @property message What is wrong.
 * @since apiLevel 1
 */
public data class AnalyzerDescriptorProblem(
    public val path: String,
    public val message: String,
)

/** The optional per-reason `gates` of a signals entry. An empty list is a value, not absent. */
internal object OptionalGateListSerializer : PresentOrAbsentSerializer<List<GateId>>(
    ListSerializer(GateId.serializer()),
)

/** The optional per-reason `strings` of a signals entry. */
internal object OptionalReasonStringsSerializer : PresentOrAbsentSerializer<ReasonStrings>(
    ReasonStrings.serializer(),
)
