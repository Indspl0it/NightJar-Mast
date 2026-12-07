package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.wiring.health.RegistryHealthFeed
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.io.File

/** The 9 check families, the fields of the live sentences and the last values while starting. */
@OptIn(ExperimentalCoroutinesApi::class)
class StatusChecksTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private val live = RegistryHealthFeed.MonitoringView(MonitoringState.LIVE, SourceState.LIVE, SourceState.LIVE)
    private val stock = RegistryHealthFeed.MonitoringView(MonitoringState.DEGRADED, SourceState.NOT_AVAILABLE, SourceState.NOT_AVAILABLE)
    private val starting = RegistryHealthFeed.MonitoringView(MonitoringState.STARTING, SourceState.OFF, SourceState.OFF)

    private val lte = SimStatus(sim = sim0, netType = NetType.NET_TYPE_LTE, encrypted = null, inService = true)

    private fun cell(type: NetType) = CellKey(net_type = type, mcc = "001", mnc = "01", tac_or_lac = 7, cell_id = 100, pci = 1, arfcn = 1300)

    private fun incident(
        id: Long,
        type: IncidentType,
        verdict: Verdict,
        startMs: Long,
        endMs: Long = startMs,
        sims: Set<SimSlot> = setOf(sim0),
        cells: List<CellKey> = emptyList(),
        signals: List<Finding> = emptyList(),
        open: Boolean = true,
    ) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = sims,
        cells = cells,
        startNs = 0L,
        endNs = 0L,
        startEpochMs = startMs,
        endEpochMs = endMs,
        open = open,
        foldCount = 1,
        signals = signals,
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private fun finding(analyzer: String, type: IncidentType) = Finding(
        analyzerId = analyzer,
        analyzerVersion = 1,
        sim = sim0,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.STRONG,
        incidentType = type,
        reason = "reason",
        signalKey = "signal",
        phenomenon = "phenomenon",
        tags = emptyList(),
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_HIGH,
        cellKey = null,
        tsElapsedNs = 0L,
        tsEpochMs = 1_000L,
    )

    /** The feed first emits before the open incidents arrive, so these tests wait for the flagged type check. */
    private fun flaggedNetworkType(summary: StatusSummary) =
        checkOf(summary, CheckKind.NETWORK_TYPE).state == CheckState.FLAGGED

    private fun checkOf(summary: StatusSummary, kind: CheckKind) =
        summary.checks.first { it.kind == kind }

    @Test
    fun theStatusHasOneResultForEachOfTheNineFamilies() {
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lte), live, 1)

        assertThat(summary.checks.map { it.kind }).containsExactlyElementsIn(CheckKind.entries)
        assertThat(CheckKind.entries).hasSize(9)
    }

    /** What the capability registry makes capable on a stock phone: no modem log capability. */
    private val stockCapable = CheckKind.entries.toSet() -
        setOf(CheckKind.IDENTITY_REQUESTS, CheckKind.LOCATION_REQUESTS, CheckKind.MODEM)

    @Test
    fun aStockPhoneSeesFiveFamiliesAndTheRestAreNotSeenNeverAFault() {
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lte), stock, 1, capable = stockCapable)

        val clear = summary.checks.filter { it.state == CheckState.CLEAR }.map { it.kind }
        val notSeen = summary.checks.filter { it.state == CheckState.NOT_SEEN }.map { it.kind }
        assertThat(clear).containsExactly(
            CheckKind.NETWORK_TYPE,
            CheckKind.CELL_IDENTITY,
            CheckKind.SERVICE,
            CheckKind.SIM,
            CheckKind.CALL_FORWARDING,
        )
        assertThat(notSeen).containsExactly(
            CheckKind.ENCRYPTION,
            CheckKind.IDENTITY_REQUESTS,
            CheckKind.LOCATION_REQUESTS,
            CheckKind.MODEM,
        )
        assertThat(summary.checks.none { it.state == CheckState.FLAGGED }).isTrue()
        assertThat(summary.verdict).isNull()
    }

    @Test
    fun withModemDataEveryFamilyThatCanBeSeenIsClear() {
        val encrypted = lte.copy(encrypted = true)
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(encrypted), live, 1)

        assertThat(summary.checks.map { it.state }.toSet()).containsExactly(CheckState.CLEAR)
    }

    @Test
    fun withoutAnySimNoFamilyReadsClear() {
        val summary = StoreVerdictFeed.summarize(
            emptyList(), emptyList(), stock, 1, seen = RadioSeen(serving = false, registration = false), capable = stockCapable,
        )

        assertThat(summary.checks.map { it.state }.toSet()).containsExactly(CheckState.NOT_SEEN)
    }

    @Test
    fun aFamilyThatThePhoneCannotSeeIsNotSeenEvenWithDataButAnIncidentStillFlagsIt() {
        val encrypted = lte.copy(encrypted = true)
        val withoutCell = CheckKind.entries.toSet() - CheckKind.CELL_IDENTITY - CheckKind.SIM

        val calm = StoreVerdictFeed.summarize(emptyList(), listOf(encrypted), live, 1, capable = withoutCell)
        val flagged = StoreVerdictFeed.summarize(
            listOf(incident(1, IncidentType.SIM_COMMAND, Verdict.WORTH_A_LOOK, 10)), listOf(encrypted), live, 99, capable = withoutCell,
        )

        assertThat(checkOf(calm, CheckKind.CELL_IDENTITY).state).isEqualTo(CheckState.NOT_SEEN)
        assertThat(checkOf(calm, CheckKind.SIM).state).isEqualTo(CheckState.NOT_SEEN)
        assertThat(checkOf(calm, CheckKind.NETWORK_TYPE).state).isEqualTo(CheckState.CLEAR)
        assertThat(checkOf(flagged, CheckKind.SIM).state).isEqualTo(CheckState.FLAGGED)
    }

    @Test
    fun beforeTheFirstCapabilityMergeEveryCheckIsNotSeen() {
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lte), stock, 1, capable = emptySet())

        assertThat(summary.checks.map { it.state }.toSet()).containsExactly(CheckState.NOT_SEEN)
        assertThat(summary.verdict).isNull()
    }

    @Test
    fun liveModemDataMakesEncryptionClearWithoutACapableDetectorUntilASimReportsAPlainLink() {
        val withoutEncryption = CheckKind.entries.toSet() - CheckKind.ENCRYPTION
        val on = lte.copy(encrypted = true)
        val off = SimStatus(sim = sim1, netType = NetType.NET_TYPE_GSM, encrypted = false, inService = true)

        val ciphered = StoreVerdictFeed.summarize(emptyList(), listOf(on), live, 1, capable = withoutEncryption)
        val notReported = StoreVerdictFeed.summarize(emptyList(), listOf(lte), live, 1, capable = withoutEncryption)
        val noModemData = StoreVerdictFeed.summarize(emptyList(), listOf(lte), stock, 1, capable = withoutEncryption)
        val onePlain = StoreVerdictFeed.summarize(emptyList(), listOf(on, off), live, 1, capable = withoutEncryption)

        assertThat(checkOf(ciphered, CheckKind.ENCRYPTION).state).isEqualTo(CheckState.CLEAR)
        assertThat(checkOf(notReported, CheckKind.ENCRYPTION).state).isEqualTo(CheckState.CLEAR)
        assertThat(checkOf(noModemData, CheckKind.ENCRYPTION).state).isEqualTo(CheckState.NOT_SEEN)
        assertThat(checkOf(onePlain, CheckKind.ENCRYPTION).state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun modemLogFamiliesWaitForTheModemDataSourceWhileItIsOffButNotOnAPhoneWithoutOne() {
        val bridgeDown = RegistryHealthFeed.MonitoringView(MonitoringState.DEGRADED, SourceState.OFF, SourceState.OFF)
        val noModemSource = RegistryHealthFeed.MonitoringView(MonitoringState.DEGRADED, SourceState.NOT_AVAILABLE, SourceState.NOT_AVAILABLE)
        val modemFamilies = listOf(CheckKind.IDENTITY_REQUESTS, CheckKind.LOCATION_REQUESTS, CheckKind.MODEM)

        val down = StoreVerdictFeed.summarize(emptyList(), listOf(lte), bridgeDown, 1)
        // Another source (for example a hook) makes the capabilities available on a phone without a modem data source.
        val other = StoreVerdictFeed.summarize(emptyList(), listOf(lte), noModemSource, 1)

        for (kind in modemFamilies) {
            assertWithMessage("$kind down").that(checkOf(down, kind).state).isEqualTo(CheckState.NOT_SEEN)
            assertWithMessage("$kind other").that(checkOf(other, kind).state).isEqualTo(CheckState.CLEAR)
        }
    }

    @Test
    fun aFamilyIsCapableWhenOneOfItsDetectorsHasItsNeedsAvailable() {
        val a = CapabilityCatalog.entries[0].id
        val b = CapabilityCatalog.entries[1].id
        val needs = mapOf(
            CheckKind.ENCRYPTION to listOf(CapabilityRequirement(all = setOf(a)), CapabilityRequirement(all = setOf(b))),
            CheckKind.MODEM to listOf(CapabilityRequirement(all = setOf(b))),
            CheckKind.SIM to listOf(CapabilityRequirement(all = setOf(a, b))),
        )
        val resolve: (CapabilityRequirement) -> FeatureAvailability = { need ->
            when {
                need.all == setOf(a) -> FeatureAvailability.Available()
                need.all == setOf(b) -> FeatureAvailability.Unknown
                else -> FeatureAvailability.Unavailable(
                    blockedBy = b,
                    status = AvailabilityStatus.UNAVAILABLE,
                    reasonKey = "reason",
                    requiredLevel = null,
                )
            }
        }

        assertThat(StoreVerdictFeed.capableFamilies(needs, resolve)).containsExactly(CheckKind.ENCRYPTION)
        assertThat(StoreVerdictFeed.capableFamilies(emptyMap(), resolve)).isEmpty()
    }

    @Test
    fun everyFamilyGetsTheNeedsOfItsBundledDetectorsAndOnlyTheNewestVersionCounts() {
        // Gradle runs the app unit tests in the app folder.
        val descriptors = File("../core/detection/src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".yaml") }
            // As in the app loader, a file that does not decode is left out.
            .mapNotNull { runCatching { AnalyzerDescriptorYaml.decode(it.readText(Charsets.UTF_8)) }.getOrNull() }
        assertThat(descriptors).isNotEmpty()

        val needs = StoreVerdictFeed.familyRequirements(descriptors)
        assertThat(needs.keys).containsExactlyElementsIn(CheckKind.entries)

        val base = descriptors.first { it.id == "null_cipher" }
        val newer = base.copy(version = base.version + 1, requires = CapabilityRequirement(all = setOf(CapabilityCatalog.entries[0].id)))
        val unlisted = base.copy(id = "a_detector_in_no_family")
        val picked = StoreVerdictFeed.familyRequirements(listOf(base, newer, unlisted))
        assertThat(picked).containsExactly(CheckKind.ENCRYPTION, listOf(newer.requires))
    }

    @Test
    fun theFeedFollowsACapabilityChange() = runTest {
        val capable = MutableStateFlow(stockCapable)
        val feed = StoreVerdictFeed(
            incidents = OpenIncidents(emptyList()),
            radio = LiveRadioState(SilentBus(), backgroundScope, { 200_000L }),
            monitoring = MutableStateFlow(live),
            clock = { 200_000L },
            capable = capable,
        )

        val before = feed.status().first()
        capable.value = CheckKind.entries.toSet()
        val after = feed.status().first()

        assertThat(checkOf(before, CheckKind.IDENTITY_REQUESTS).state).isEqualTo(CheckState.NOT_SEEN)
        // The radio sent nothing in this test, so only the modem log families can turn clear.
        assertThat(checkOf(after, CheckKind.IDENTITY_REQUESTS).state).isEqualTo(CheckState.CLEAR)
    }

    @Test
    fun aRegistrationStateAloneMakesTheServiceCheckVisibleWithoutALiveSim() {
        val summary = StoreVerdictFeed.summarize(
            emptyList(), listOf(lte), stock, 1, seen = RadioSeen(serving = false, registration = true),
        )

        assertThat(checkOf(summary, CheckKind.SERVICE).state).isEqualTo(CheckState.CLEAR)
        assertThat(checkOf(summary, CheckKind.CELL_IDENTITY).state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun anIncidentFlagsTheFamilyOfItsStrongestFinding() {
        val downgrade = incident(
            1, IncidentType.SIM_ID_REQUESTED, Verdict.LIKELY_ATTACK, 10,
            signals = listOf(finding("network_downgrade", IncidentType.FORCED_2G)),
        )
        val clone = incident(2, IncidentType.UNTRUSTED_TOWER, Verdict.WORTH_A_LOOK, 20)

        val summary = StoreVerdictFeed.summarize(listOf(downgrade, clone), listOf(lte), live, 99)

        assertThat(checkOf(summary, CheckKind.NETWORK_TYPE).incidentId).isEqualTo(IncidentId(1))
        assertThat(checkOf(summary, CheckKind.IDENTITY_REQUESTS).state).isNotEqualTo(CheckState.FLAGGED)
        assertThat(checkOf(summary, CheckKind.CELL_IDENTITY).verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun anIncidentMarkedAsFalseAlarmLeavesTheVerdictAndTheChecks() {
        val flagged = incident(1, IncidentType.SERVICE_DROPPED, Verdict.WORTH_A_LOOK, 10)
        val before = StoreVerdictFeed.summarize(listOf(flagged), listOf(lte), live, 99)
        assertThat(before.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(before.leadIncident).isEqualTo(IncidentId(1))

        val marked = flagged.copy(userVerdict = UserVerdict.FALSE_ALARM)
        val after = StoreVerdictFeed.summarize(listOf(marked), listOf(lte), live, 99)

        assertThat(after.verdict).isNull()
        assertThat(after.leadIncident).isNull()
        assertThat(checkOf(after, CheckKind.SERVICE).state).isNotEqualTo(CheckState.FLAGGED)
        // Another open incident still leads.
        val other = incident(2, IncidentType.UNTRUSTED_TOWER, Verdict.WORTH_A_LOOK, 20)
        assertThat(StoreVerdictFeed.summarize(listOf(marked, other), listOf(lte), live, 99).leadIncident).isEqualTo(IncidentId(2))
    }

    @Test
    fun everyIncidentTypeThatHasAFamilyFlagsIt() {
        val expected = mapOf(
            IncidentType.ENCRYPTION_OFF to CheckKind.ENCRYPTION,
            IncidentType.FORCED_2G to CheckKind.NETWORK_TYPE,
            IncidentType.SIM_ID_REQUESTED to CheckKind.IDENTITY_REQUESTS,
            IncidentType.LOCATION_REQUESTED to CheckKind.LOCATION_REQUESTS,
            IncidentType.UNTRUSTED_TOWER to CheckKind.CELL_IDENTITY,
            IncidentType.SERVICE_DROPPED to CheckKind.SERVICE,
            IncidentType.LOCKED_OUT to CheckKind.SERVICE,
            IncidentType.SIM_COMMAND to CheckKind.SIM,
            IncidentType.FORWARDING_CHANGED to CheckKind.CALL_FORWARDING,
            IncidentType.MODEM_CRASHED to CheckKind.MODEM,
        )
        for ((type, kind) in expected) {
            val summary = StoreVerdictFeed.summarize(
                listOf(incident(1, type, Verdict.WORTH_A_LOOK, 10)), listOf(lte), live, 99,
            )
            assertThat(checkOf(summary, kind).state).isEqualTo(CheckState.FLAGGED)
        }
    }

    @Test
    fun aNoteFlagsNoCheck() {
        val note = incident(1, IncidentType.DEVICE_INTEGRITY, Verdict.INFO, 10)

        val summary = StoreVerdictFeed.summarize(listOf(note), listOf(lte), live, 99)

        assertThat(summary.checks.none { it.state == CheckState.FLAGGED }).isTrue()
    }

    @Test
    fun anInfoIncidentOfAFamilyTypeFlagsNoCheck() {
        for (type in listOf(IncidentType.ENCRYPTION_OFF, IncidentType.SIM_COMMAND, IncidentType.NETWORK_DOWNGRADED)) {
            val info = incident(1, type, Verdict.INFO, 10)

            val summary = StoreVerdictFeed.summarize(listOf(info), listOf(lte), live, 99)

            assertThat(summary.checks.none { it.state == CheckState.FLAGGED }).isTrue()
        }
    }

    @Test
    fun aFlaggedCheckHoldsTheSimTheTimeAndHowLongEncryptionWasOff() {
        val off = incident(1, IncidentType.ENCRYPTION_OFF, Verdict.LIKELY_ATTACK, 10_000, endMs = 190_000, sims = setOf(sim1))

        val check = checkOf(StoreVerdictFeed.summarize(listOf(off), listOf(lte), live, 300_000), CheckKind.ENCRYPTION)

        assertThat(check.sim).isEqualTo(sim1)
        assertThat(check.atMs).isEqualTo(10_000L)
        assertThat(check.durationMs).isEqualTo(180_000L)
    }

    @Test
    fun anIncidentOnTwoSimsIsAboutAllSimsAndAnEventHasNoDuration() {
        val both = incident(1, IncidentType.LOCATION_REQUESTED, Verdict.WORTH_A_LOOK, 10, endMs = 90_000, sims = setOf(sim0, sim1))

        val check = checkOf(StoreVerdictFeed.summarize(listOf(both), listOf(lte), live, 99), CheckKind.LOCATION_REQUESTS)

        assertThat(check.sim).isNull()
        assertThat(check.durationMs).isNull()
    }

    @Test
    fun aDropHoldsTheTypeBeforeAndAfter() {
        val drop = incident(
            1, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 10,
            cells = listOf(cell(NetType.NET_TYPE_LTE), cell(NetType.NET_TYPE_GSM)),
        )

        val summary = StoreVerdictFeed.summarize(
            listOf(drop), listOf(lte), live, 99, previousNet = mapOf(IncidentId(1) to NetType.NET_TYPE_NR_SA),
        )

        val check = checkOf(summary, CheckKind.NETWORK_TYPE)
        assertThat(check.fromNetType).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(check.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
    }

    @Test
    fun aDropWithoutCellsTakesTheTypeOfTheSimNow() {
        val drop = incident(1, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 10)
        val onGsm = lte.copy(netType = NetType.NET_TYPE_GSM)

        val check = checkOf(StoreVerdictFeed.summarize(listOf(drop), listOf(onGsm), live, 99), CheckKind.NETWORK_TYPE)

        assertThat(check.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
        assertThat(check.fromNetType).isNull()
    }

    @Test
    fun aTypeBeforeThatEqualsTheTypeAfterIsLeftOut() {
        val drop = incident(1, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 10, cells = listOf(cell(NetType.NET_TYPE_GSM)))

        val check = checkOf(
            StoreVerdictFeed.summarize(listOf(drop), listOf(lte), live, 99, previousNet = mapOf(IncidentId(1) to NetType.NET_TYPE_GSM)),
            CheckKind.NETWORK_TYPE,
        )

        assertThat(check.fromNetType).isNull()
    }

    @Test
    fun whileStartingTheSimRowsHoldTheLastValuesAndTheirTime() {
        val last = LastKnown(listOf(lte.copy(inService = true)), atMs = 5_000L)

        val summary = StoreVerdictFeed.summarize(emptyList(), emptyList(), starting, 90_000, lastKnown = last)

        assertThat(summary.monitoring).isEqualTo(MonitoringState.STARTING)
        assertThat(summary.sims).isEqualTo(last.sims)
        assertThat(summary.updatedMs).isEqualTo(5_000L)
        // Last values are not live data: no check reads clear from them.
        assertThat(summary.checks.map { it.state }.toSet()).containsExactly(CheckState.NOT_SEEN)
    }

    @Test
    fun theLastValuesAreNotUsedOnceTheRadioReportsOrTheMonitoringIsLive() {
        val last = LastKnown(listOf(lte.copy(netType = NetType.NET_TYPE_GSM)), atMs = 5_000L)

        val withLive = StoreVerdictFeed.summarize(emptyList(), listOf(lte), starting, 90_000, lastKnown = last)
        val monitored = StoreVerdictFeed.summarize(emptyList(), emptyList(), live, 90_000, lastKnown = last)

        assertThat(withLive.sims).containsExactly(lte)
        assertThat(withLive.updatedMs).isEqualTo(90_000L)
        assertThat(monitored.sims).isEmpty()
        assertThat(monitored.updatedMs).isEqualTo(90_000L)
    }

    @Test
    fun aRollupKeyNamesACellularTypeOrNothing() {
        assertThat(StoreVerdictFeed.typeOfRollupKey("lte")).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(StoreVerdictFeed.typeOfRollupKey("nr_sa")).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(StoreVerdictFeed.typeOfRollupKey("iwlan")).isNull()
        assertThat(StoreVerdictFeed.typeOfRollupKey("none")).isNull()
        assertThat(StoreVerdictFeed.typeOfRollupKey("unspecified")).isNull()
        assertThat(StoreVerdictFeed.typeOfRollupKey("nonsense")).isNull()
    }

    @Test
    fun theDominantTypeHasTheMostTimeAndWifiCallingNeverWins() {
        assertThat(StoreVerdictFeed.dominantType(mapOf("lte" to 10L, "umts" to 50L))).isEqualTo(NetType.NET_TYPE_UMTS)
        assertThat(StoreVerdictFeed.dominantType(mapOf("iwlan" to 99L, "lte" to 1L))).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(StoreVerdictFeed.dominantType(mapOf("iwlan" to 99L))).isNull()
        assertThat(StoreVerdictFeed.dominantType(emptyMap())).isNull()
    }

    // The feed: the type before a drop and the last values come from the sample store.

    private class SilentBus : EventBus {
        private val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 8)
        override suspend fun publish(events: List<NormalizedEvent>) = events.forEach { flow.emit(it) }
        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)
        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }
        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private class OpenIncidents(initial: List<Incident>) : IncidentStore {
        val open = MutableStateFlow(initial)
        override suspend fun upsert(incident: Incident): IncidentId = incident.id
        override suspend fun addFindings(id: IncidentId, findings: List<Finding>) = Unit
        override suspend fun get(id: IncidentId): Incident? = open.value.firstOrNull { it.id == id }
        override fun observeOpen(): Flow<List<Incident>> = open
        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> = emptyList()
        override suspend fun markReviewed(id: IncidentId) = Unit
        override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) = Unit
    }

    private class RecordingSamples(
        private val rows: List<CellSample> = emptyList(),
        private val rollups: List<SampleRollup> = emptyList(),
        private val failing: Boolean = false,
    ) : SampleStore {
        var sampleReads = 0
        override suspend fun appendSamples(samples: List<CellSample>) = Unit
        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
            sampleReads++
            if (failing) error("store down")
            return rows.filter { it.sim == sim && it.tsMs in fromMs..toMs }
        }
        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> {
            if (failing) error("store down")
            return rollups.filter { it.sim == sim && it.bucketStartMs in fromMs..toMs }
        }
        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    private fun sample(tsMs: Long, type: NetType) = CellSample(tsMs = tsMs, sim = sim0, netType = type, screenOn = true)

    @Test
    fun theFeedReadsTheTypeBeforeADropOnceAndKeepsIt() = runTest {
        val drop = incident(
            7, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 100_000,
            cells = listOf(cell(NetType.NET_TYPE_GSM)),
        )
        val samples = RecordingSamples(
            rows = listOf(
                sample(60_000, NetType.NET_TYPE_NR_SA),
                sample(90_000, NetType.NET_TYPE_LTE),
                // Recorded after the drop began and before the incident: already on 2G, so it is no "before".
                sample(99_000, NetType.NET_TYPE_GSM),
            ),
        )
        val feed = StoreVerdictFeed(
            incidents = OpenIncidents(listOf(drop)),
            radio = LiveRadioState(SilentBus(), backgroundScope, { 200_000L }),
            monitoring = MutableStateFlow(live),
            clock = { 200_000L },
            samples = samples,
        )

        val first = feed.status().first { flaggedNetworkType(it) }
        val second = feed.status().first { flaggedNetworkType(it) }

        val check = checkOf(first, CheckKind.NETWORK_TYPE)
        assertThat(check.fromNetType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(check.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
        assertThat(checkOf(second, CheckKind.NETWORK_TYPE).fromNetType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(samples.sampleReads).isEqualTo(1)
    }

    @Test
    fun aFailedSampleReadLeavesTheTypeBeforeEmptyAndIsLoggedOnce() = runTest {
        val drop = incident(7, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 100_000, cells = listOf(cell(NetType.NET_TYPE_GSM)))
        val samples = RecordingSamples(failing = true)
        val lines = mutableListOf<String>()
        val feed = StoreVerdictFeed(
            incidents = OpenIncidents(listOf(drop)),
            radio = LiveRadioState(SilentBus(), backgroundScope, { 200_000L }),
            monitoring = MutableStateFlow(live),
            clock = { 200_000L },
            samples = samples,
            log = { lines += it },
        )

        val check = checkOf(feed.status().first { flaggedNetworkType(it) }, CheckKind.NETWORK_TYPE)
        feed.status().first { flaggedNetworkType(it) }

        assertThat(check.state).isEqualTo(CheckState.FLAGGED)
        assertThat(check.fromNetType).isNull()
        assertThat(check.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
        assertThat(samples.sampleReads).isEqualTo(1)
        assertThat(lines).hasSize(1)
    }

    @Test
    fun theFeedFillsTheLastValuesWhileTheMonitoringStarts() = runTest {
        val rollups = listOf(
            SampleRollup(sim0, bucketStartMs = 100_000L, samples = 60, msByNetType = mapOf("lte" to 60_000L), medianRsrp = -90.0),
            SampleRollup(sim0, bucketStartMs = 160_000L, samples = 30, msByNetType = mapOf("nr_sa" to 30_000L), medianRsrp = -80.0),
            SampleRollup(sim1, bucketStartMs = 120_000L, samples = 10, msByNetType = mapOf("umts" to 10_000L), medianRsrp = null),
        )
        val feed = StoreVerdictFeed(
            incidents = OpenIncidents(emptyList()),
            radio = LiveRadioState(SilentBus(), backgroundScope, { 200_000L }),
            monitoring = MutableStateFlow(starting),
            clock = { 200_000L },
            samples = RecordingSamples(rollups = rollups),
        )

        val summary = feed.status().first()

        assertThat(summary.monitoring).isEqualTo(MonitoringState.STARTING)
        assertThat(summary.sims.map { it.sim to it.netType }).containsExactly(
            sim0 to NetType.NET_TYPE_NR_SA,
            sim1 to NetType.NET_TYPE_UMTS,
        ).inOrder()
        assertThat(summary.sims.all { it.encrypted == null }).isTrue()
        assertThat(summary.updatedMs).isEqualTo(160_000L)
    }

    @Test
    fun aStoreThatFailsWhileStartingGivesNoLastValuesAndNoFault() = runTest {
        val lines = mutableListOf<String>()
        val feed = StoreVerdictFeed(
            incidents = OpenIncidents(emptyList()),
            radio = LiveRadioState(SilentBus(), backgroundScope, { 200_000L }),
            monitoring = MutableStateFlow(starting),
            clock = { 200_000L },
            samples = RecordingSamples(failing = true),
            log = { lines += it },
        )

        val summary = feed.status().first()

        assertThat(summary.sims).isEmpty()
        assertThat(summary.verdict).isNull()
        assertThat(summary.updatedMs).isEqualTo(200_000L)
        assertThat(lines).isNotEmpty()
    }
}
