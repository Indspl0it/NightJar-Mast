package dev.nightjar.mast.app.wiring.readmodels

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.mute.MuteRepository
import dev.nightjar.mast.alerts.mute.MuteResult
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.alerts.mute.UnmuteResult
import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.app.wiring.research.BundledDescriptors
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.DetectorRow
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityDescriptor
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.checks.CheckFamilies
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.status.check.vm.CheckMuteControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import javax.inject.Provider
import javax.inject.Singleton
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry as CapabilityView

/**
 * [CheckDetailReader] on the bundled detector descriptors, the capability registry, the status feed,
 * the incident store and the mute rows of the alert pipeline.
 *
 * - Detectors: the analyzers of the family ([CheckFamilies.analyzersOf]) that the app ships, each at its
 *   newest version. A detector whose descriptor is off by default is [DetectorState.OFF]. A detector
 *   whose needs the registry makes available runs. Otherwise it is not available, with the reason that
 *   the blocking capability gives ([unavailableReason]). Nothing is emitted before the registry merged
 *   its inputs, so an unknown state never reads as "not on this phone".
 * - Source: the first needed capability that works, else the one that blocks ([sourceOf]). The catalog
 *   tiers decide, never a phone model.
 * - State: flagged when a check of the family is flagged for a SIM, clear when one reads clear, else not seen.
 * - Incidents: the incidents of the last 30 days whose family is [CheckKind], newest first. The window
 *   is taken at each read, and the store is read again at each change of the incident table.
 * - Related protections: [CheckRelatedFeatures], only the ones that the app ships a descriptor for.
 * - Mute: the family is muted while every incident type of the family is muted for all SIMs
 *   ([CheckMutes.muteOf]). A mute changes alerts only.
 *
 * A source that fails is logged and reads as empty, so the screen never shows a fault for it. No timer runs.
 */
class StoreCheckDetailReader(
    private val descriptors: suspend () -> List<AnalyzerDescriptor>,
    private val capabilities: CapabilityView,
    private val status: () -> Flow<StatusSummary>,
    private val incidents: IncidentStore,
    private val changes: TableChanges,
    private val featureIds: suspend () -> Set<String>,
    private val mutes: () -> Flow<ActiveMutes>,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) : CheckDetailReader {

    override fun check(kind: CheckKind): Flow<CheckDetail> {
        val analyzers = CheckFamilies.analyzersOf(kind)
        val detectors: Flow<List<DetectorRow>?> = flow {
            val own = withContext(io) { newestOf(descriptors(), analyzers) }
            emitAll(
                combine(capabilities.availability, capabilities.tier) { map, tier ->
                    rowsOf(own, map, tier, capabilities::resolve)
                },
            )
        }.catch { e ->
            if (e is CancellationException) throw e
            log("The detectors of a check could not be read (${e.javaClass.simpleName}).")
            emit(emptyList())
        }
        val state = status().map { stateOf(kind, it) }
            .catch { e ->
                if (e is CancellationException) throw e
                log("The status of a check could not be read (${e.javaClass.simpleName}).")
                emit(CheckState.NOT_SEEN)
            }
            .onStart { emit(CheckState.NOT_SEEN) }
            .distinctUntilChanged()
        val recent = changes.readsOnChange(ReadTables.INCIDENT, context = io) {
            val now = clock().coerceAtLeast(0L)
            familyIncidents(kind, incidents.list((now - WINDOW_MS).coerceAtLeast(0L), now, ReadLimits.MAX_ITEMS))
        }.onStart { emit(emptyList()) }
        val related = flow {
            val shipped = withContext(io) { featureIds() }
            emit(CheckRelatedFeatures.of(kind).filter { it in shipped })
        }.catch { e ->
            if (e is CancellationException) throw e
            log("The related protections of a check could not be read (${e.javaClass.simpleName}).")
            emit(emptyList())
        }
        val mute = mutes().map { CheckMutes.muteOf(kind, it, clock()) }
            .catch { e ->
                if (e is CancellationException) throw e
                emit(null)
            }
            .onStart { emit(null) }
            .distinctUntilChanged()
        return combine(detectors.filterNotNull(), state, recent, related, mute) { rows, s, ids, rel, m ->
            CheckDetail(kind = kind, state = s, detectors = rows, incidents = ids, relatedFeatureIds = rel, mute = m)
        }.distinctUntilChanged()
    }

    companion object {
        /** The incidents of this long before now belong to the check. */
        const val WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

        /** The newest version of each descriptor of [analyzers], in the order of [analyzers]. */
        internal fun newestOf(all: List<AnalyzerDescriptor>, analyzers: List<String>): List<AnalyzerDescriptor> {
            val byId = all.groupBy { it.id }
            return analyzers.mapNotNull { id -> byId[id]?.maxByOrNull { it.version } }
        }

        /**
         * The rows of [own], or null while the registry has not merged its inputs (an unknown state is
         * never shown as a limit).
         */
        internal fun rowsOf(
            own: List<AnalyzerDescriptor>,
            availability: Map<CapabilityId, Availability>,
            tier: Tier?,
            resolve: (CapabilityRequirement) -> FeatureAvailability,
        ): List<DetectorRow>? {
            val rows = ArrayList<DetectorRow>(own.size)
            for (descriptor in own) {
                val resolved = resolve(descriptor.requires)
                if (resolved is FeatureAvailability.Unknown) return null
                rows += rowOf(descriptor, resolved, availability, tier)
            }
            return rows
        }

        private fun rowOf(
            descriptor: AnalyzerDescriptor,
            resolved: FeatureAvailability,
            availability: Map<CapabilityId, Availability>,
            tier: Tier?,
        ): DetectorRow {
            val blocked = (resolved as? FeatureAvailability.Unavailable)?.blockedBy
            val source = sourceOf(descriptor.requires, availability, tier, blocked)
            return when {
                !descriptor.defaultEnabled -> DetectorRow(descriptor.id, source, DetectorState.OFF)
                resolved is FeatureAvailability.Available -> DetectorRow(descriptor.id, source, DetectorState.RUNNING)
                else -> DetectorRow(
                    descriptor.id,
                    source,
                    DetectorState.NOT_AVAILABLE,
                    unavailableReason(resolved as? FeatureAvailability.Unavailable, tier),
                )
            }
        }

        /**
         * Where a detector gets its data: the first needed capability that works, else the capability
         * that blocks it, else the first one it names. A detector that needs only context data reads
         * the Android radio interface.
         */
        internal fun sourceOf(
            requires: CapabilityRequirement,
            availability: Map<CapabilityId, Availability>,
            tier: Tier?,
            blocked: CapabilityId?,
        ): DetectorSource {
            val named = (requires.all + requires.any).filter { it in CapabilityCatalog && it.kind in SOURCE_KINDS }
            val working = named.firstOrNull { (availability[it]?.status).isUsable() }
            val pick = working ?: blocked?.takeIf { it in named } ?: named.firstOrNull()
            val entry = pick?.let { CapabilityCatalog[it] } ?: return DetectorSource.ANDROID_RADIO
            return classify(entry, tier)
        }

        private fun classify(entry: CapabilityDescriptor, tier: Tier?): DetectorSource = when {
            entry.kind == CapabilityKind.OEM || entry.minInstallLevel == InstallLevel.L3 -> DetectorSource.FRAMEWORK
            entry.typicalTiers == setOf(Tier.T4) -> DetectorSource.SECURITY_EVENTS
            Tier.T5 in entry.typicalTiers -> DetectorSource.ANDROID_RADIO
            // Decoded identity and security rows: the radio security events on a phone without the
            // modem port, else the modem logs.
            tier == Tier.T4 && Tier.T4 in entry.typicalTiers -> DetectorSource.SECURITY_EVENTS
            else -> DetectorSource.MODEM_LOGS
        }

        /**
         * Why a detector cannot run, from the capability that blocks it:
         * - the install level that would enable it (the LSPosed module, the boot module);
         * - plaintext modem logs, when the phone has encrypted modem logs and the capability comes from
         *   plain modem log messages;
         * - else the phone does not expose the data.
         */
        internal fun unavailableReason(blocked: FeatureAvailability.Unavailable?, tier: Tier?): UnavailableReason {
            val entry = blocked?.blockedBy?.let { CapabilityCatalog[it] }
            val level = blocked?.requiredLevel
                ?: entry?.minInstallLevel?.takeIf { blocked?.status == AvailabilityStatus.NEEDS_INSTALL }
            return when {
                level == InstallLevel.L3 -> UnavailableReason.NEEDS_LSPOSED
                level == InstallLevel.L2 -> UnavailableReason.NEEDS_BOOT_MODULE
                entry != null && (tier == Tier.T1 || tier == Tier.T3) && Tier.T2 in entry.typicalTiers ->
                    UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS
                else -> UnavailableReason.NOT_ON_THIS_PHONE
            }
        }

        /** Flagged when one result of [kind] is flagged, clear when one reads clear, else not seen. */
        internal fun stateOf(kind: CheckKind, summary: StatusSummary): CheckState {
            val results = summary.checks.filter { it.kind == kind }.map { it.state }
            return when {
                CheckState.FLAGGED in results -> CheckState.FLAGGED
                CheckState.CLEAR in results -> CheckState.CLEAR
                else -> CheckState.NOT_SEEN
            }
        }

        /** The IDs of the incidents of [kind] in [list], newest first, each once. */
        internal fun familyIncidents(kind: CheckKind, list: List<Incident>): List<IncidentId> =
            list.asSequence()
                .filter { CheckFamilies.familyOf(it) == kind }
                .sortedWith(compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value })
                .map { it.id }
                .distinct()
                .toList()

        private fun AvailabilityStatus?.isUsable(): Boolean =
            this == AvailabilityStatus.AVAILABLE || this == AvailabilityStatus.DEGRADED

        private val SOURCE_KINDS = setOf(CapabilityKind.OBS, CapabilityKind.SYS, CapabilityKind.OEM)
    }
}

/**
 * The protections that relate to each check family, by feature ID, in display order. Data only: a new
 * protection joins a family with a line here. The reader shows only the IDs that the app ships.
 */
object CheckRelatedFeatures {
    private val BY_KIND: Map<CheckKind, List<String>> = mapOf(
        CheckKind.ENCRYPTION to listOf("require_encryption", "block_2g"),
        CheckKind.NETWORK_TYPE to listOf("block_2g", "block_3g", "redirection_hardening"),
        CheckKind.IDENTITY_REQUESTS to listOf("avoid_suspect_cell", "reject_backoff"),
        CheckKind.LOCATION_REQUESTS to listOf("lpp_gating", "supl_xtra_control", "disable_mdt", "coarse_location"),
        CheckKind.CELL_IDENTITY to listOf("avoid_suspect_cell", "qcom_fake_bts_barring"),
        CheckKind.SERVICE to listOf("avoid_suspect_cell", "reject_backoff"),
        CheckKind.SIM to listOf("esim_change_confirm"),
        CheckKind.CALL_FORWARDING to listOf("forwarding_revert"),
        CheckKind.MODEM to listOf("qcom_fake_bts_barring", "disable_log_upload", "telemetry_firewall"),
    )

    /** The related feature IDs of [kind], each once. */
    fun of(kind: CheckKind): List<String> = BY_KIND[kind].orEmpty().distinct()
}

/**
 * The mute of a check family over the mute rows of the alert pipeline. A family mutes through the
 * incident types that it owns ([CheckFamilies.BY_INCIDENT_TYPE]), for all SIMs: the alert decider
 * then mutes every incident of those types. Muting changes alerts only: detection, the incident
 * record, the verdict and the protection rules go on.
 */
object CheckMutes {
    /** The signal IDs (incident type keys) that mute [kind]. */
    fun signalsOf(kind: CheckKind): List<String> =
        CheckFamilies.BY_INCIDENT_TYPE.filterValues { it == kind }.keys.map { it.key }.sorted()

    /**
     * The mute of [kind] at [nowMs], or null when one of its signals has no active mute for all SIMs. It
     * ends with the first signal whose mute ends; null [CheckMute.untilMs] when none of them ends.
     */
    fun muteOf(kind: CheckKind, active: ActiveMutes, nowMs: Long): CheckMute? {
        val signals = signalsOf(kind)
        if (signals.isEmpty() || !active.known) return null
        val rows = active.activeAt(nowMs).filter { it.sim == null }
        // The end of each signal: the latest end of its rows, or no end when one row has none.
        val ends = ArrayList<Long>(signals.size)
        for (signal in signals) {
            val own = rows.filter { it.signalId == signal }
            if (own.isEmpty()) return null
            if (own.any { it.untilMs == null }) continue
            own.mapNotNull { it.untilMs }.maxOrNull()?.let { ends += it }
        }
        return CheckMute(untilMs = ends.minOrNull())
    }
}

/**
 * [CheckMuteControl] on the mute repository of the alert pipeline. Mute adds one row for each incident
 * type of the family, for all SIMs; unmute ends each active all-SIM row of those types. True only when
 * every row was saved. A failure is reported, never retried.
 */
class RepositoryCheckMuteControl(
    private val repository: () -> MuteRepository,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : CheckMuteControl {

    override suspend fun mute(kind: CheckKind, untilMs: Long?): Boolean {
        val signals = CheckMutes.signalsOf(kind)
        if (signals.isEmpty()) return false
        val mutes = repository()
        var saved = true
        for (signal in signals) {
            val result = mutes.muteUntil(signal, null, untilMs, MuteSource.SETTINGS)
            if (result !is MuteResult.Muted && result !is MuteResult.AlreadyMuted) {
                NjLog.w(TAG, "A check mute was not saved: $result")
                saved = false
            }
        }
        return saved
    }

    override suspend fun unmute(kind: CheckKind): Boolean {
        val signals = CheckMutes.signalsOf(kind).toSet()
        val mutes = repository()
        var saved = true
        val rows = mutes.active.value.activeAt(nowMs()).filter { it.sim == null && it.signalId in signals }
        for (row in rows) {
            when (val result = mutes.unmute(row.id)) {
                UnmuteResult.UNMUTED, UnmuteResult.ALREADY_UNMUTED, UnmuteResult.NOT_FOUND -> Unit
                UnmuteResult.CLOCK_NOT_VALID, UnmuteResult.FAILED -> {
                    NjLog.w(TAG, "A check unmute was not saved: $result")
                    saved = false
                }
            }
        }
        return saved
    }

    private companion object {
        const val TAG = "NightJarCheckMute"
    }
}

/** Binds the Check screen to the detectors, the incidents, the protections and the mute rows. */
@Module
@InstallIn(SingletonComponent::class)
object CheckDetailWiringModule {
    private const val TAG = "NightJarCheck"

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun checkDetailReader(
        descriptors: BundledDescriptors,
        capabilities: CapabilityView,
        verdicts: Provider<VerdictFeed>,
        incidents: IncidentStore,
        changes: TableChanges,
        features: FeatureDescriptorSource,
        mutes: Provider<MuteRepository>,
    ): CheckDetailReader = StoreCheckDetailReader(
        descriptors = { descriptors.all() },
        capabilities = capabilities,
        status = { verdicts.get().status() },
        incidents = incidents,
        changes = changes,
        featureIds = { features.descriptors().mapTo(HashSet()) { it.id } },
        mutes = { mutes.get().active },
        clock = System::currentTimeMillis,
        log = { NjLog.w(TAG, it) },
    )

    @Provides
    @Singleton
    fun checkMuteControl(mutes: Provider<MuteRepository>): CheckMuteControl =
        RepositoryCheckMuteControl(repository = mutes::get)
}
