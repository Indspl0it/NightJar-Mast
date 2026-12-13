package dev.nightjar.mast.ui.protect.shield

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.protect.state.lsposed.HookStatusReader
import dev.nightjar.mast.ui.protect.state.lsposed.lsposedAvailability
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.categoryOf
import dev.nightjar.mast.ui.protect.home.vm.effectiveLevel
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import dev.nightjar.mast.ui.protect.state.simcount.ProtectSimCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** A one-line note in the shield sheet. */
enum class ShieldNotice {
    /** The change has no enforcement path yet. Nothing changed. */
    NOT_AVAILABLE_YET,

    /** The change could not be saved. Nothing changed. */
    FAILED,

    /** The modem restart did not run or did not finish. */
    RESTART_FAILED,
}

/** What the user chose for a shield: the level decides, or the shield is on or off whatever the level is. */
enum class ShieldChoice {
    /** No user override. The level decides. */
    LEVEL_DEFAULT,

    /** The user turned the shield on. */
    ON,

    /** The user turned the shield off. */
    OFF,
}

/** The state of the shield sheet. */
sealed interface ShieldSheetUiState {
    /** The descriptors are loading. */
    data object Loading : ShieldSheetUiState

    /** NightJar knows no feature with this ID. */
    data class Unknown(val featureId: String) : ShieldSheetUiState

    /** The feature list could not be read, so the sheet cannot say what the feature is. */
    data class NotReadable(val featureId: String) : ShieldSheetUiState

    /**
     * The sheet content.
     *
     * @property key The built-in entry, when there is one.
     * @property title The descriptor title, when a descriptor gives it.
     * @property reason The descriptor summary (the reason), when a descriptor gives it.
     * @property cost The descriptor cost line, when a descriptor gives it.
     * @property blockedThisWeek The blocks this week, or null when no source reports the shield.
     * @property showLadder True for the network-type shield: the sheet shows the allowed ladder.
     * @property restartRequired True when the change needs a modem restart.
     * @property home The screen that is the one place to change this feature, or null when this
     *   sheet is that place. The sheet then shows the value and a link, and has no switch.
     * @property saving True while the change is being written.
     * @property paused True when the reconciler paused the feature, because the phone changed the
     *   setting back too often. The sheet offers Resume.
     * @property voiceWarning True when VoLTE is off and 2G is blocked on the SIM of the sheet, so calls
     *   may not work. The sheet says so in plain words. It stops nothing.
     * @property voiceHold Why 2G stays on although the shield is on: the voice path of the SIM is not
     *   ready. The sheet says why in one plain line. Null when nothing holds.
     * @property resuming True while the resume is being written.
     * @property choice The user's setting for the SIM of the sheet: level default, On or Off.
     * @property level The effective level of the phone, or null when not known.
     * @property levelDefaultOn What the level sets for this shield: true for On, false for Off, null when the
     *   level preset is neither (for example "suggest") or not known.
     * @property category The group of the shield on Protect.
     * @property simNumbers The SIMs in the phone, counted from 1. The scope control shows when there are two or more.
     * @property scopeSim The SIM that the setting applies to, counted from 1, or null for every SIM.
     * @property levelDefaults What each level sets for this shield: true for On, false for Off. A level whose preset
     *   is neither is not listed.
     * @property canRestartModem True when the app binds the modem restart action, so the sheet can offer Restart modem.
     * @property lastChanges The last changes of this shield, newest first.
     * @property related The check family that watches what this shield guards, or null when no family
     *   lists a detector of the shield or no check reader is bound.
     * @property honestLimit The descriptor line of what the feature cannot see or do, when a descriptor gives it.
     *   A shield that is absent on this phone shows it as the reason.
     * @property restartPending True when the shield needs a modem restart and its newest change was read back after
     *   the modem last came up, so the modem does not run the change yet. It turns false at the next modem restart.
     * @property partsNotAtValue The parts of a group setting that do not have their value now, while the setting is
     *   on. Not empty means the setting is partly on.
     */
    data class Ready(
        val featureId: String,
        val key: ShieldKey?,
        val title: StringRef?,
        val reason: StringRef?,
        val cost: StringRef?,
        val icon: String,
        val on: Boolean,
        val availability: ShieldAvailability,
        val blockedThisWeek: Int?,
        val showLadder: Boolean,
        val restartRequired: Boolean,
        val home: ShieldHome?,
        val notice: ShieldNotice? = null,
        val saving: Boolean = false,
        val paused: Boolean = false,
        val voiceWarning: Boolean = false,
        val voiceHold: ShieldVoiceHold? = null,
        val resuming: Boolean = false,
        val choice: ShieldChoice = ShieldChoice.LEVEL_DEFAULT,
        val level: Level? = null,
        val levelDefaultOn: Boolean? = null,
        val category: ShieldCategoryKey = ShieldCategoryKey.NETWORK,
        val simNumbers: List<Int> = emptyList(),
        val scopeSim: Int? = null,
        val levelDefaults: List<Pair<Level, Boolean>> = emptyList(),
        val canRestartModem: Boolean = false,
        val lastChanges: List<ChangeEntry> = emptyList(),
        val related: RelatedCheckState? = null,
        val applied: List<AppliedRow> = emptyList(),
        val appliedUnreadable: Boolean = false,
        val stockKey: String? = null,
        val carriers: Map<Int, String> = emptyMap(),
        val lastChangesUnreadable: Boolean = false,
        val stateUnreadable: Boolean = false,
        val honestLimit: StringRef? = null,
        val restartPending: Boolean = false,
        val partsNotAtValue: List<ShieldPart> = emptyList(),
    ) : ShieldSheetUiState
}

/**
 * The related check row of a shield sheet.
 *
 * @property kind The check family.
 * @property state The state of the family now, or null when the status is not visible.
 * @property verdict The verdict of a flagged family, or null.
 */
data class RelatedCheckState(val kind: CheckKind, val state: CheckState?, val verdict: Verdict? = null)

/**
 * What one check family lists: its detector IDs and the features that it names as related.
 */
data class FamilyLinks(val detectorIds: Set<String> = emptySet(), val featureIds: Set<String> = emptySet())

/**
 * The check family of the shield [featureId], in catalog order: first a family that names the feature as
 * related, then a family whose detectors include one of the [analyzerIds] of the shield descriptor. Null
 * when none does.
 */
fun relatedFamilyOf(featureId: String, analyzerIds: Collection<String>, families: Map<CheckKind, FamilyLinks>): CheckKind? =
    CheckKind.entries.firstOrNull { kind -> featureId in families[kind]?.featureIds.orEmpty() }
        ?: CheckKind.entries.firstOrNull { kind -> families[kind]?.detectorIds.orEmpty().any { it in analyzerIds } }

/** The related check state of [kind] from the status summary, or a not-visible state when it has no entry. */
fun relatedStateOf(kind: CheckKind, summary: StatusSummary?): RelatedCheckState {
    val checks = summary?.checks.orEmpty().filter { it.kind == kind }
    // One family can have a row per SIM: a flagged row wins, then a clear one.
    val shown = checks.filter { it.state == CheckState.FLAGGED }.maxByOrNull { it.verdict?.code ?: -1 }
        ?: checks.firstOrNull { it.state == CheckState.CLEAR }
        ?: checks.firstOrNull()
    return RelatedCheckState(kind, shown?.state, shown?.verdict)
}

/**
 * Builds the sheet state for [featureId]. [descriptors] is null while it loads. A feature that is
 * neither a descriptor nor a built-in shield is unknown. A shield with no reported state is "not
 * available yet" and off. A feature that needs the LSPosed plug-in takes its availability from the plug-in
 * state [hook] (see [lsposedAvailability]).
 */
fun shieldSheetState(
    featureId: String,
    descriptors: List<FeatureDescriptor>?,
    state: ProtectionState?,
    simIndex: Int?,
    hook: HookState? = HookState.ACTIVE,
): ShieldSheetUiState {
    if (descriptors == null) return ShieldSheetUiState.Loading
    val descriptor = descriptors.firstOrNull { it.id == featureId }
    val key = ShieldKey.of(featureId)
    if (descriptor == null && key == null) return ShieldSheetUiState.Unknown(featureId)
    val reported = state?.shields.orEmpty().let { shields ->
        shields.firstOrNull { it.featureId == featureId && it.sim?.index == simIndex }
            ?: shields.firstOrNull { it.featureId == featureId && it.sim == null }
    }
    val reportedAvailability = when {
        reported == null -> ShieldAvailability.NOT_AVAILABLE_YET
        !reported.available -> ShieldAvailability.NOT_ON_THIS_PHONE
        else -> ShieldAvailability.AVAILABLE
    }
    val availability = descriptor?.let { lsposedAvailability(it.minInstallLevel, hook, reportedAvailability) }
        ?: reportedAvailability
    return ShieldSheetUiState.Ready(
        featureId = featureId,
        key = key,
        title = descriptor?.title,
        reason = descriptor?.summary,
        cost = descriptor?.cost?.text,
        icon = key?.icon ?: DEFAULT_ICON,
        on = availability == ShieldAvailability.AVAILABLE && reported?.enabled == true,
        availability = availability,
        blockedThisWeek = reported?.blockedThisWeek,
        showLadder = key == ShieldKey.BLOCK_2G,
        restartRequired = descriptor?.restartRequired == true,
        home = shieldHomeOf(featureId),
        category = descriptor?.let { categoryOf(it.category) } ?: ShieldCategoryKey.NETWORK,
        honestLimit = descriptor?.honestLimit,
    )
}

/** The level default of a descriptor for [level]: true for On, false for Off, null for any other preset. */
fun levelDefaultOf(descriptor: FeatureDescriptor?, level: Level?): Boolean? {
    val preset = when (level) {
        Level.WATCH -> descriptor?.presets?.watch
        Level.GUARD -> descriptor?.presets?.guard
        Level.LOCKDOWN -> descriptor?.presets?.lockdown
        null -> null
    } ?: return null
    return when (preset) {
        PresetValue.On, PresetValue.ShieldOn, PresetValue.OnWhereAvailable -> true
        PresetValue.Off, PresetValue.ShieldOff -> false
        else -> null
    }
}

/**
 * The user's setting of [featureId] for the SIM of the sheet. An override of the SIM wins over an override
 * of the whole phone. No override means the level decides.
 */
fun shieldChoiceOf(desired: List<DesiredStateEntry>, featureId: String, simIndex: Int?): ShieldChoice {
    val overrides = desired.filter { it.featureId == featureId && it.source == "override" }
    val entry = overrides.firstOrNull { simIndex != null && it.sim.index == simIndex }
        ?: overrides.firstOrNull { it.sim.isDevice }
        ?: overrides.firstOrNull()
    return when (entry?.value) {
        "on" -> ShieldChoice.ON
        "off" -> ShieldChoice.OFF
        else -> ShieldChoice.LEVEL_DEFAULT
    }
}

/**
 * The shield sheet model. It reads the descriptors and the protection state when a module binds
 * them.
 *
 * A toggle stores a user override through the policy engine: "on" when the shield is off, "off"
 * when it is on, for the SIM of the sheet or for the whole phone, and the switch shows the policy
 * value back. Without a policy engine the sheet says that the change is not available yet. A
 * feature that has its one control on a rules screen ([ShieldHome]) shows its value and a link
 * there, and a toggle does nothing.
 */
@HiltViewModel
class ShieldSheetViewModel internal constructor(
    reader: ProtectionStateReader?,
    descriptorSource: FeatureDescriptorSource?,
    private val engine: PolicyEngineApi? = null,
    private val driftHolds: ShieldDriftHolds? = null,
    private val voicePath: ShieldVoicePath? = null,
    private val voiceHolds: ShieldVoiceHolds? = null,
    journal: JournalReadModel? = null,
    checkReader: CheckDetailReader? = null,
    verdicts: VerdictFeed? = null,
    private val restarts: RestartActions? = null,
    control: EnforcementControl? = null,
    radio: RadioLiveFeed? = null,
    health: HealthFeed? = null,
    private val bootMs: () -> Long = { 0L },
    private val hookStatus: HookStatusReader? = null,
    private val parts: ShieldPartsNotAtValue? = null,
) : ViewModel() {

    @Inject
    internal constructor(
        reader: Optional<ProtectionStateReader>,
        descriptorSource: Optional<FeatureDescriptorSource>,
        engine: Optional<PolicyEngineApi>,
        driftHolds: Optional<ShieldDriftHolds>,
        voicePath: Optional<ShieldVoicePath>,
        voiceHolds: Optional<ShieldVoiceHolds>,
        journal: Optional<JournalReadModel>,
        checkReader: Optional<CheckDetailReader>,
        verdicts: Optional<VerdictFeed>,
        restarts: Optional<RestartActions>,
        control: Optional<EnforcementControl>,
        radio: Optional<RadioLiveFeed>,
        health: Optional<HealthFeed>,
        hookStatus: HookStatusReader,
        parts: Optional<ShieldPartsNotAtValue>,
    ) : this(
        reader.orElse(null),
        descriptorSource.orElse(null),
        engine.orElse(null),
        driftHolds.orElse(null),
        voicePath.orElse(null),
        voiceHolds.orElse(null),
        journal.orElse(null),
        checkReader.orElse(null),
        verdicts.orElse(null),
        restarts.orElse(null),
        control.orElse(null),
        radio.orElse(null),
        health.orElse(null),
        { System.currentTimeMillis() - SystemClock.elapsedRealtime() },
        hookStatus,
        parts.orElse(null),
    )

    private val target = MutableStateFlow<Target?>(null)
    private val local = MutableStateFlow(LocalState())

    /** True after the protection state source failed, until it emits again. */
    private val stateFailed = MutableStateFlow(false)

    /** True after the feature list failed to read. The sheet then says so in place of "unknown feature". */
    @Volatile
    private var descriptorsFailed = false

    private val states: Flow<ProtectionState?> = reader?.let { source ->
        source.state()
            .map<ProtectionState, ProtectionState?> { it }
            .onEach { stateFailed.value = false }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "protection state not readable: ${error.javaClass.simpleName}")
                stateFailed.value = true
                emit(null)
            }
            .onStart { emit(null) }
    } ?: flowOf(null)

    private val descriptors: Flow<List<FeatureDescriptor>?> = flow<List<FeatureDescriptor>?> {
        val list = try {
            descriptorSource?.descriptors().orEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            NjLog.w(TAG, "feature descriptors not readable: ${error.javaClass.simpleName}")
            null
        }
        descriptorsFailed = list == null
        emit(list.orEmpty())
    }.onStart { emit(null) }

    /** The paused features. Empty without a binding or when the source fails. */
    private val held: Flow<Set<HeldFeature>> = driftHolds?.let { source ->
        source.held
            .catch { error ->
                if (error is CancellationException) throw error
                // Without the pause list the sheet shows no pause line and no Resume action.
                NjLog.w(TAG, "paused features not readable: ${error.javaClass.simpleName}")
                emit(emptySet())
            }
            .onStart { emit(emptySet()) }
    } ?: flowOf(emptySet())

    /** The SIMs in the phone from the last state, or null when not known. */
    @Volatile
    private var sims: List<SimSlot>? = null

    /** True when the sheet must warn that calls may not work. It is read again at each state change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val voiceWarning: Flow<Boolean> = voicePath?.let { source ->
        combine(target, states) { t, _ -> t }
            .mapLatest { t ->
                if (t == null) {
                    false
                } else {
                    try {
                        source.noVoicePath(t.featureId, t.simIndex)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        // The voice path check is a warning only; without it the sheet shows no warning.
                        NjLog.w(TAG, "voice path not readable: ${error.javaClass.simpleName}")
                        false
                    }
                }
            }
            .onStart { emit(false) }
    } ?: flowOf(false)

    /** Why 2G stays on for the SIM of the sheet. It changes with the IMS registration events. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val voiceHold: Flow<ShieldVoiceHold?> = voiceHolds?.let { source ->
        target.flatMapLatest { t ->
            if (t == null) {
                flowOf(null)
            } else {
                source.hold(t.featureId, t.simIndex).catch { error ->
                    if (error is CancellationException) throw error
                    NjLog.w(TAG, "voice hold not readable: ${error.javaClass.simpleName}")
                    emit(null)
                }
            }
        }.onStart { emit(null) }
    } ?: flowOf(null)

    /** The last changes of the feature of the sheet. A failing source gives null: "not readable". */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val lastChanges: Flow<List<ChangeEntry>?> = journal?.let { source ->
        target.flatMapLatest { t ->
            if (t == null) {
                flowOf(emptyList())
            } else {
                source.lastChangesOf(t.featureId, LAST_CHANGES)
                    .map<List<ChangeEntry>, List<ChangeEntry>?> { it }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        NjLog.w(TAG, "last changes not readable: ${error.javaClass.simpleName}")
                        emit(null)
                    }
            }
        }.onStart { emit(emptyList()) }
    } ?: flowOf(emptyList())

    /**
     * The live journal rows of the feature of the sheet: where it applied, was read back, is held or
     * failed. A failing source gives null: "not readable".
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val appliedRows: Flow<List<AppliedRow>?> = journal?.let { source ->
        target.map { it?.featureId }
            .distinctUntilChanged()
            .flatMapLatest { featureId ->
                if (featureId == null) {
                    flowOf(emptyList())
                } else {
                    source.appliedNow()
                        .map<List<AppliedRow>, List<AppliedRow>?> { rows -> rows.filter { it.featureId == featureId } }
                        .catch { error ->
                            if (error is CancellationException) throw error
                            NjLog.w(TAG, "applied changes not readable: ${error.javaClass.simpleName}")
                            emit(null)
                        }
                }
            }
            .distinctUntilChanged()
            .onStart { emit(emptyList()) }
    } ?: flowOf(emptyList())

    /**
     * The detectors and the related features of every check family, kept up to date while the sheet shows. A
     * family that cannot be read lists nothing. Null without a check reader.
     */
    private val familyLinks: Flow<Map<CheckKind, FamilyLinks>>? = checkReader?.let { source ->
        combine(
            CheckKind.entries.map { kind ->
                source.check(kind)
                    .map<CheckDetail, Pair<CheckKind, FamilyLinks>> { detail ->
                        kind to FamilyLinks(
                            detectorIds = detail.detectors.map { it.detectorId }.toSet(),
                            featureIds = detail.relatedFeatureIds.toSet(),
                        )
                    }
                    .onStart { emit(kind to FamilyLinks()) }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        NjLog.w(TAG, "check family ${kind.key} not readable: ${error.javaClass.simpleName}")
                        emit(kind to FamilyLinks())
                    }
            },
        ) { pairs -> pairs.toMap() }
    }

    /** The status of every check family. Null until it reports, and when it cannot be read. */
    private val status: Flow<StatusSummary?> = verdicts?.status()
        ?.map<StatusSummary, StatusSummary?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "check status not readable: ${error.javaClass.simpleName}")
            emit(null)
        }
        ?: flowOf(null)

    /** The related check of the shield of the sheet, or null. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val related: Flow<RelatedCheckState?> = familyLinks?.let { families ->
        combine(target, descriptors) { t, d ->
            t?.let { RelatedKey(t.featureId, d?.firstOrNull { it.id == t.featureId }?.analyzerIds.orEmpty()) }
        }
            .distinctUntilChanged()
            .flatMapLatest { key ->
                if (key == null) {
                    flowOf(null)
                } else {
                    families
                        .map { relatedFamilyOf(key.featureId, key.analyzerIds, it) }
                        .distinctUntilChanged()
                        .flatMapLatest { kind ->
                            if (kind == null) flowOf(null) else status.map { relatedStateOf(kind, it) }
                        }
                }
            }
            .onStart { emit(null) }
    } ?: flowOf(null)

    private data class RelatedKey(val featureId: String, val analyzerIds: List<String>)

    private val desired: Flow<List<DesiredStateEntry>> = engine?.desired ?: flowOf(emptyList())

    /**
     * The value that the phone had before NightJar changed the feature of the sheet: the stock value that the
     * enforcement journal saved, as the word "on" or "off". Null when the journal saved none, or has no word for
     * it. It is read again each time the live changes change.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val stockKey: Flow<String?> = control?.let { source ->
        combine(target, appliedRows) { t, _ -> t }
            .mapLatest { t ->
                if (t == null) {
                    null
                } else {
                    try {
                        stockKeyOf(source.restorePreview().orEmpty(), t.featureId, t.simIndex)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        NjLog.w(TAG, "stock value not readable: ${error.javaClass.simpleName}")
                        null
                    }
                }
            }
            .distinctUntilChanged()
            .onStart { emit(null) }
    } ?: flowOf(null)

    /** The carrier name of each SIM slot (counted from 0) that has one, from the live radio state. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val carriers: Flow<Map<Int, String>> = radio?.let { feed ->
        states.map { s -> ProtectSimCount.sims(s)?.map { it.index }.orEmpty() }
            .distinctUntilChanged()
            .flatMapLatest { slots ->
                if (slots.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    combine(
                        slots.map { index ->
                            feed.live(SimSlot(index))
                                .map<_, Pair<Int, String?>> { index to it.carrierName }
                                .catch { error ->
                                    if (error is CancellationException) throw error
                                    NjLog.w(TAG, "carrier name not readable: ${error.javaClass.simpleName}")
                                    emit(index to null)
                                }
                                .onStart { emit(index to null) }
                        },
                    ) { pairs -> pairs.mapNotNull { (index, name) -> name?.let { index to it } }.toMap() }
                }
            }
            .distinctUntilChanged()
            .onStart { emit(emptyMap()) }
    } ?: flowOf(emptyMap())

    /**
     * When the modem last came up: the end of its newest restart, or the phone start when no restart is on
     * record. Null without a health source, or while it does not answer: the sheet then claims no pending
     * restart. It changes at each modem restart event; nothing polls.
     */
    private val modemStartedMs: Flow<Long?> = health?.health()
        ?.map<HealthStatus, Long?> { status ->
            maxOf(bootMs(), status.restarts.maxOfOrNull { it.atMs + it.durationMs } ?: 0L)
        }
        ?.distinctUntilChanged()
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "modem restarts not readable: ${error.javaClass.simpleName}")
            emit(null)
        }
        ?: flowOf(null)

    /**
     * The parts of the sheet's group setting that do not have their value now. It reads again at each journal
     * change (a part applies in its own transaction), and never on a timer. Empty without a parts source, or
     * while it cannot be read.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val partIds: Flow<List<ShieldPartGap>> = parts?.let { source ->
        target.map { it?.featureId }
            .distinctUntilChanged()
            .flatMapLatest { featureId ->
                if (featureId == null) {
                    flowOf(emptyList())
                } else {
                    val changes: Flow<Unit> = journal?.appliedNow()?.map { }?.catch { emit(Unit) } ?: flowOf(Unit)
                    changes.onStart { emit(Unit) }
                        .mapLatest { source.of(featureId) }
                        .catch { error ->
                            if (error is CancellationException) throw error
                            NjLog.w(TAG, "group parts not readable: ${error.javaClass.simpleName}")
                            emit(emptyList())
                        }
                }
            }
            .distinctUntilChanged()
            .onStart { emit(emptyList()) }
    } ?: flowOf(emptyList())

    private class Lookups(
        val stockKey: String?,
        val carriers: Map<Int, String>,
        val modemStartedMs: Long?,
        val partIds: List<ShieldPartGap>,
    )

    private val lookups: Flow<Lookups> =
        combine(stockKey, carriers, modemStartedMs, partIds) { s, c, m, p -> Lookups(s, c, m, p) }

    private val journalSide: Flow<JournalSide> = combine(
        combine(desired, lastChanges, related, appliedRows, stateFailed) { d, c, r, a, f -> JournalSide(d, c, r, a, f) },
        lookups,
    ) { side, look ->
        side.copy(stockKey = look.stockKey, carriers = look.carriers, modemStartedMs = look.modemStartedMs, partIds = look.partIds)
    }

    private data class JournalSide(
        val desired: List<DesiredStateEntry>,
        val changes: List<ChangeEntry>?,
        val related: RelatedCheckState?,
        val applied: List<AppliedRow>?,
        val stateFailed: Boolean,
        val stockKey: String? = null,
        val carriers: Map<Int, String> = emptyMap(),
        val modemStartedMs: Long? = null,
        val partIds: List<ShieldPartGap> = emptyList(),
    )

    private class Extras(
        val held: Set<HeldFeature>,
        val voiceWarning: Boolean,
        val voiceHold: ShieldVoiceHold?,
        val hook: HookState?,
    )

    /** The LSPosed plug-in state. Without a hook status source the sheet counts the plug-in as active. */
    private val hookState: Flow<HookState?> = hookStatus?.state ?: flowOf(HookState.ACTIVE)

    private val statesAndHolds: Flow<Pair<ProtectionState?, Extras>> =
        combine(states, held, voiceWarning, voiceHold, hookState) { s, h, v, w, k -> s to Extras(h, v, w, k) }

    /** The single sheet state. */
    val uiState: StateFlow<ShieldSheetUiState> =
        combine(target, descriptors, statesAndHolds, local, journalSide) { t, d, sh, l, (desiredNow, changes, rel, applied, stateFail, stock, carrierNames, started, partsOff) ->
            if (t == null) return@combine ShieldSheetUiState.Loading
            val (s, extras) = sh
            val h = extras.held
            sims = ProtectSimCount.sims(s)
            // One SIM, no SIM, or a SIM that is not in the phone: the sheet is for the whole phone.
            val simIndex = ProtectSimCount.target(t.simIndex, sims)?.index
            val level = s?.let(::effectiveLevel)
            when (val built = shieldSheetState(t.featureId, d, s, simIndex, extras.hook)) {
                is ShieldSheetUiState.Ready -> built.copy(
                    choice = l.savingChoice ?: shieldChoiceOf(desiredNow, t.featureId, simIndex),
                    level = level,
                    levelDefaultOn = levelDefaultOf(d?.firstOrNull { it.id == t.featureId }, level),
                    levelDefaults = Level.entries.mapNotNull { lv ->
                        levelDefaultOf(d?.firstOrNull { it.id == t.featureId }, lv)?.let { on -> lv to on }
                    },
                    canRestartModem = restarts != null,
                    simNumbers = sims?.map { it.index + 1 }.orEmpty(),
                    scopeSim = simIndex?.plus(1),
                    lastChanges = changes.orEmpty(),
                    lastChangesUnreadable = changes == null,
                    restartPending = built.restartRequired && restartPendingOf(changes.orEmpty(), started),
                    partsNotAtValue = if (built.on) partsOf(partsOff, d.orEmpty()) else emptyList(),
                    related = rel,
                    applied = applied.orEmpty(),
                    appliedUnreadable = applied == null,
                    // The journal stock wins; a group setting without an open change has its own stock word.
                    stockKey = stock ?: parts?.stockKeyOf(t.featureId),
                    carriers = carrierNames,
                    stateUnreadable = stateFail,
                    on = l.savingValue ?: built.on,
                    notice = l.notice,
                    saving = l.savingValue != null,
                    paused = h.any { it.featureId == t.featureId },
                    voiceWarning = extras.voiceWarning,
                    voiceHold = extras.voiceHold,
                    resuming = l.resuming,
                )
                is ShieldSheetUiState.Unknown -> if (descriptorsFailed) ShieldSheetUiState.NotReadable(t.featureId) else built
                else -> built
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ShieldSheetUiState.Loading)

    /** The user tapped Resume on a paused feature: the pause ends and the reconciler runs again. */
    fun onResume() {
        val ready = uiState.value as? ShieldSheetUiState.Ready ?: return
        if (!ready.paused || ready.resuming) return
        val holds = driftHolds ?: return
        local.update { it.copy(resuming = true, notice = null) }
        viewModelScope.launch {
            val notice = try {
                holds.resume(ready.featureId)
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ShieldNotice.FAILED
            }
            local.update { it.copy(resuming = false, notice = notice) }
        }
    }

    /** The user tapped Restart modem. The restart runs at once, except during a call. */
    fun onRestartModem() {
        val action = restarts ?: return
        local.update { it.copy(notice = null) }
        viewModelScope.launch {
            val outcome = try {
                action.restartModem()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "modem restart from the shield sheet failed: ${error.javaClass.simpleName}")
                RestartOutcome.FAILED
            }
            if (outcome != RestartOutcome.DONE) NjLog.w(TAG, "modem restart from the shield sheet: ${outcome.name.lowercase()}")
            local.update { it.copy(notice = if (outcome == RestartOutcome.DONE) null else ShieldNotice.RESTART_FAILED) }
        }
    }

    /** Starts a new opening of the sheet. It clears the note of an earlier opening. */
    fun show(featureId: String, simIndex: Int?) {
        val next = Target(featureId, simIndex)
        val hadNotice = local.value.notice != null
        local.update { it.copy(notice = null) }
        target.update { next }
        NjLog.i(TAG, "shield sheet: open sim=${simIndex?.let { it + 1 } ?: "all"} stale_notice=${if (hadNotice) "yes" else "no"}")
    }

    /** The user moved the switch. The opposite value goes to the policy engine as an override. */
    fun onToggle() {
        val ready = uiState.value as? ShieldSheetUiState.Ready ?: return
        val leftover = ready.takesOffOnly()
        if (!ready.takesChange() && !leftover) return
        if (ready.saving) return
        val policy = engine
        if (policy == null) {
            local.update { it.copy(notice = ShieldNotice.NOT_AVAILABLE_YET) }
            return
        }
        // An absent shield with a change still applied can only go off.
        val next = if (leftover) false else !ready.on
        val sim = ProtectSimCount.target(target.value?.simIndex, sims) ?: SimSlot.DEVICE
        local.update { it.copy(savingValue = next, notice = null) }
        viewModelScope.launch {
            val notice = try {
                policy.setOverride(sim, ready.featureId, if (next) VALUE_ON else VALUE_OFF)
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ShieldNotice.FAILED
            }
            local.update { it.copy(savingValue = null, notice = notice) }
        }
    }

    /**
     * The user chose Level default, On or Off for the SIM of the sheet (or the whole phone). It applies at
     * once: Level default removes the override, On and Off store one. The segment shows the choice while it
     * is written. A feature with its one control on a rules screen, and a shield this phone cannot use, take
     * no choice. Without a policy engine the sheet says the change is not available and changes nothing.
     */
    fun onChoose(choice: ShieldChoice) {
        val ready = uiState.value as? ShieldSheetUiState.Ready ?: return
        val offOnly = ready.takesOffOnly()
        if (!ready.takesChange() && !(offOnly && choice == ShieldChoice.OFF)) return
        // Turn off of an absent shield is sent again while its change is still applied: the button stays live.
        if (ready.saving || (ready.choice == choice && !offOnly)) return
        val policy = engine
        if (policy == null) {
            local.update { it.copy(notice = ShieldNotice.NOT_AVAILABLE_YET) }
            return
        }
        val sim = ProtectSimCount.target(target.value?.simIndex, sims) ?: SimSlot.DEVICE
        local.update { it.copy(savingChoice = choice, savingValue = ready.on, notice = null) }
        viewModelScope.launch {
            val notice = try {
                policy.setOverride(
                    sim,
                    ready.featureId,
                    when (choice) {
                        ShieldChoice.LEVEL_DEFAULT -> null
                        ShieldChoice.ON -> VALUE_ON
                        ShieldChoice.OFF -> VALUE_OFF
                    },
                )
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ShieldNotice.FAILED
            }
            local.update { it.copy(savingChoice = null, savingValue = null, notice = notice) }
        }
    }

    /**
     * The user chose where the setting applies: [simNumber] counted from 1, or null for every SIM. The next
     * choice goes to that scope. A SIM that is not in the phone is ignored.
     */
    fun onScope(simNumber: Int?) {
        val current = target.value ?: return
        val known = sims?.map { it.index + 1 }.orEmpty()
        if (simNumber != null && simNumber !in known) return
        target.update { current.copy(simIndex = simNumber?.minus(1)) }
    }

    private data class Target(val featureId: String, val simIndex: Int?)

    /**
     * The state that only this sheet knows.
     *
     * @property savingValue The switch value that is being written, shown until the write ends.
     * @property resuming True while a resume is being written.
     */
    private data class LocalState(
        val notice: ShieldNotice? = null,
        val savingValue: Boolean? = null,
        val savingChoice: ShieldChoice? = null,
        val resuming: Boolean = false,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val LAST_CHANGES = 3
        const val VALUE_ON = "on"
        const val VALUE_OFF = "off"
        const val TAG = "NjPolicy"
    }
}

/**
 * One part of a group setting: its feature ID, its title (null when no descriptor names it) and the reason key
 * why the group setting could not set it (null when none is known).
 */
data class ShieldPart(val featureId: String, val title: StringRef?, val reasonKey: String? = null)

/** The parts [gaps] with the titles of their descriptors, in the order of [gaps]. */
internal fun partsOf(gaps: List<ShieldPartGap>, descriptors: List<FeatureDescriptor>): List<ShieldPart> =
    gaps.map { gap -> ShieldPart(gap.featureId, descriptors.firstOrNull { it.id == gap.featureId }?.title, gap.reasonKey) }

/**
 * True when the shield is absent on this phone but a NightJar change of it is still applied, for example after
 * an update that dropped the feature for this phone. The sheet then takes Off only, which puts the saved values
 * back through the journal; On and the level default change nothing.
 */
internal fun ShieldSheetUiState.Ready.takesOffOnly(): Boolean =
    availability == ShieldAvailability.NOT_ON_THIS_PHONE &&
        home == null &&
        applied.any { it.state != AppliedState.FAILED }

/**
 * True when the sheet takes a change of the user. It takes none for a shield that is absent on this phone,
 * that needs the LSPosed plug-in while the plug-in is absent or its hooks have not linked, or that has its one
 * control on a rules screen. A shield with no reported state yet still takes a change: the policy engine stores it.
 */
internal fun ShieldSheetUiState.Ready.takesChange(): Boolean =
    availability != ShieldAvailability.NOT_ON_THIS_PHONE &&
        availability != ShieldAvailability.NEEDS_LSPOSED &&
        availability != ShieldAvailability.HOOK_NOT_LINKED &&
        home == null

/**
 * True when the newest change in [changes] (newest first) was read back after the modem last came up
 * ([modemStartedMs]), so a setting that takes effect at the next modem start does not run yet. It counts a change
 * to On and a change back to the stock value alike. False when the modem start is not known: the sheet then
 * claims nothing.
 */
internal fun restartPendingOf(changes: List<ChangeEntry>, modemStartedMs: Long?): Boolean {
    val started = modemStartedMs ?: return false
    val newest = changes.firstOrNull { it.outcome == ChangeOutcome.READ_BACK } ?: return false
    val readback = newest.readbackMs ?: return false
    return readback > started
}

/**
 * The stock value of [featureId] from the restore preview [items]: the word ("on" or "off") of the value that a
 * restore puts back. A row for [simIndex] wins over a row for another SIM. Null when no row has a saved stock
 * value with a word. It never guesses.
 */
internal fun stockKeyOf(items: List<RestorePreviewItem>, featureId: String, simIndex: Int?): String? {
    val own = items.filter { it.featureId == featureId && it.stockSaved && it.stockKey != null }
    return (own.firstOrNull { simIndex != null && it.simIndex == simIndex } ?: own.firstOrNull())?.stockKey
}

private const val DEFAULT_ICON = "shield"
