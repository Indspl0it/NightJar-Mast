package dev.nightjar.mast.app.wiring.health

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.detectioninputs.AppInputClaims
import dev.nightjar.mast.app.wiring.detectioninputs.ContextClaims
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DiagPresence
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.StoreHealth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class RegistryHealthFeedTest {

    private var now = DAY_START + HOUR
    private val registry = PipelineHealthRegistry { now }
    private val feed = RegistryHealthFeed(registry, { now }, { ZoneOffset.UTC })

    private val up = BridgeAvailability(BridgeAvailabilityState.UP, diag = DiagPresence.PRESENT)

    @Test
    fun withNoReportsTheBridgeAndModemDataReadUnknownAndMonitoringIsStarting() = runTest {
        val status = feed.health().first()

        assertThat(status.bridge).isEqualTo(SourceState.UNKNOWN)
        assertThat(status.modemData).isEqualTo(SourceState.UNKNOWN)
        assertThat(status.monitoring).isEqualTo(MonitoringState.STARTING)
        assertThat(status.batteryPercentPerDay).isNull()
    }

    @Test
    fun monitoringIsLiveUnlessAComponentReportsAFault() = runTest {
        registry.updateCapabilities(
            // A missing capability alone does not make monitoring degraded.
            mapOf(CapabilityId("future.nr_ntn") to availability(AvailabilityStatus.UNAVAILABLE)),
        )
        BridgeHealthSources.report(registry, up)
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)

        registry.report("analyzer:null_cipher@0", PipelineHealth(SourceState.DEGRADED, "health_not_live"))
        val status = feed.health().first()
        assertThat(status.monitoring).isEqualTo(MonitoringState.DEGRADED)
        assertThat(status.sources.map { it.sourceId }).contains("analyzer:null_cipher@0")
    }

    @Test
    fun componentsThatAreNotAvailableOrNotKnownNeverDegradeMonitoring() = runTest {
        registry.updateCapabilities(mapOf(CapabilityId("future.nr_ntn") to availability(AvailabilityStatus.UNAVAILABLE)))
        BridgeHealthSources.report(registry, up)
        registry.report("hook:telephony", PipelineHealth(SourceState.NOT_AVAILABLE, "health_not_live"))
        registry.report("analyzer:null_cipher@0", PipelineHealth(SourceState.UNKNOWN, "health_not_live"))

        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)

        // An off component is not a fault of the data, a degraded one is.
        registry.report("monitoring_service", PipelineHealth(SourceState.OFF, "health_not_live"))
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)
        registry.report("detection", PipelineHealth(SourceState.DEGRADED, "health_not_live"))
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.DEGRADED)
    }

    @Test
    fun capabilitiesThatAreNotKnownYetAreNeutralAndMonitoringStartsLive() = runTest {
        // A working phone before the capability probe ends: the capabilities are an unknown, not a fault.
        BridgeHealthSources.report(registry, up)

        assertThat(registry.blindSpots.value.map { it.component })
            .contains(PipelineHealthRegistry.CAPABILITIES_COMPONENT)
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)
    }

    @Test
    fun detectorOnlyCapabilityClaimsThatArePartlyUsableReadNeutral() = runTest {
        // The claims that feed only detectors say "degraded" on a stock phone: precise call state with
        // only the phone permission, learned 2G without location use, partial framework streams.
        // Degraded means usable: the claim ranks providers (a full provider wins over a partial one),
        // so the claim stays, and the health side shows no blind spot and no fault for it.
        registry.updateCapabilities(
            mapOf(
                AppInputClaims.CALL_STATE to AppInputClaims.callState(phonePermission = true),
                ContextClaims.TWO_G_LEARNED to ContextClaims.twoGLearned(StoreHealth.State.OPEN, locationUseOn = false),
                // The partial streams of the AOSP backend: call forwarding, throughput, package list.
                CapabilityId("obs.ss.forwarding_query") to availability(AvailabilityStatus.DEGRADED),
                CapabilityId("obs.throughput") to availability(AvailabilityStatus.DEGRADED),
                CapabilityId("obs.fw.package_permissions") to availability(AvailabilityStatus.DEGRADED),
            ),
        )
        BridgeHealthSources.report(registry, up)

        assertThat(AppInputClaims.callState(phonePermission = true).status).isEqualTo(AvailabilityStatus.DEGRADED)
        assertThat(registry.blindSpots.value.mapNotNull { it.capability }).isEmpty()
        assertThat(registry.blindSpots.value.map { it.component })
            .doesNotContain(PipelineHealthRegistry.CAPABILITIES_COMPONENT)
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(feed.monitoring().first()).isEqualTo(MonitoringState.LIVE)
    }

    @Test
    fun capabilitiesThatAreNotKnownDoNotHideARealFault() = runTest {
        BridgeHealthSources.report(registry, up)
        registry.report("detection", PipelineHealth(SourceState.DEGRADED, "health_not_live"))

        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.DEGRADED)
    }

    @Test
    fun noRootIsBlindNotStarting() = runTest {
        registry.updateCapabilities(emptyMap())
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.NO_ROOT))

        val status = feed.health().first()
        assertThat(status.bridge).isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(status.monitoring).isEqualTo(MonitoringState.BLIND)
    }

    @Test
    fun anUpBridgeStaysStartingUntilTheProbeResultEventAndThenIsLiveWithALimitWhenNoDiagIsFound() = runTest {
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.UP, diag = DiagPresence.UNKNOWN))

        feed.health().test {
            val first = awaitItem()
            assertThat(first.bridge).isEqualTo(SourceState.LIVE)
            assertThat(first.modemData).isEqualTo(SourceState.UNKNOWN)
            assertThat(first.monitoring).isEqualTo(MonitoringState.STARTING)

            // No timer: time alone changes nothing.
            advanceTimeBy(24L * 60 * 60 * 1_000)
            expectNoEvents()

            // The probe failure event: the DIAG probe finds no DIAG.
            BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.UP, diag = DiagPresence.ABSENT))
            val later = awaitItem()
            // No DIAG on this phone is a limit, not a fault: monitoring is live and the modem data
            // row reads not available.
            assertThat(later.monitoring).isEqualTo(MonitoringState.LIVE)
            assertThat(later.modemData).isEqualTo(SourceState.NOT_AVAILABLE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aPhoneWithoutDiagReadsLiveAndOnlyARealFaultDegradesIt() = runTest {
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.NO_DIAG))

        val status = feed.health().first()
        assertThat(status.bridge).isEqualTo(SourceState.LIVE)
        assertThat(status.modemData).isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)

        registry.report("detection", PipelineHealth(SourceState.DEGRADED, "health_not_live"))
        assertThat(feed.health().first().monitoring).isEqualTo(MonitoringState.DEGRADED)
    }

    @Test
    fun modemDataThatStoppedIsStillBlind() = runTest {
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.DOWN))

        val status = feed.health().first()
        assertThat(status.modemData).isEqualTo(SourceState.OFF)
        assertThat(status.monitoring).isEqualTo(MonitoringState.BLIND)
    }

    @Test
    fun aDiagCheckWithNoAnswerKeepsTheModemDataLiveAndIsNotBlind() = runTest {
        registry.updateCapabilities(emptyMap())
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.UP, diag = DiagPresence.NO_ANSWER))

        val status = feed.health().first()
        assertThat(status.modemData).isEqualTo(SourceState.LIVE)
        assertThat(status.monitoring).isNotEqualTo(MonitoringState.BLIND)
    }

    @Test
    fun aBridgeThatIsStillConnectingStaysStarting() = runTest {
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.UNKNOWN))

        feed.health().test {
            assertThat(awaitItem().monitoring).isEqualTo(MonitoringState.STARTING)
            advanceTimeBy(24L * 60 * 60 * 1_000)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun restartsOfTheLastWeekComeFromTheStoreInTimeOrder() = runTest {
        val asked = mutableListOf<Pair<Long, Long>>()
        val stored = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            restarts = { from, to ->
                asked += from to to
                listOf(ModemRestart(atMs = now - 2_000, durationMs = 0), ModemRestart(atMs = now - 5_000, durationMs = 0))
            },
        )

        val status = stored.health().first()

        assertThat(status.restarts.map { it.atMs }).containsExactly(now - 5_000, now - 2_000).inOrder()
        assertThat(asked.first()).isEqualTo((now - RegistryHealthFeed.RESTART_WINDOW_MS) to now)
    }

    @Test
    fun theRestartListIsReadAgainAtARefreshEventAndNotOnATimer() = runTest {
        val refresh = MutableSharedFlow<Unit>()
        var reads = 0
        val feed = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            restarts = { _, _ ->
                reads++
                listOf(ModemRestart(atMs = now - reads, durationMs = 0))
            },
            refreshOn = refresh,
        )

        val lists = mutableListOf<List<ModemRestart>>()
        val job = backgroundScope.launch { feed.health().collect { lists += it.restarts } }
        runCurrent()
        assertThat(reads).isEqualTo(1)

        // Hours pass: no read.
        advanceTimeBy(24L * 60 * 60 * 1_000)
        runCurrent()
        assertThat(reads).isEqualTo(1)

        refresh.emit(Unit)
        runCurrent()
        assertThat(reads).isEqualTo(2)
        assertThat(lists.last().single().atMs).isEqualTo(now - 2)
        job.cancel()
    }

    @Test
    fun simServicesComeFromTheirSourceAndTheFeedNeverReadsTheBattery() = runTest {
        val sim = dev.nightjar.mast.dal.api.plugin.SimSlot(0)
        val withSources = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            simServices = { _, _ ->
                listOf(dev.nightjar.mast.core.api.read.SimServices(sim, callForwarding = true, simAppsChanged = false))
            },
        )

        val last = withSources.health().first()

        assertThat(last.simServices.single().callForwarding).isTrue()
        // The battery use is a root dump: only the Health screen reads it, never this feed.
        assertThat(last.batteryPercentPerDay).isNull()
    }

    @Test
    fun aFailedSimServicesReadGivesNoListAndNoCrash() = runTest {
        val failing = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            simServices = { _, _ -> error("store") },
        )

        val status = failing.health().first()

        assertThat(status.simServices).isEmpty()
    }

    @Test
    fun theSharedHealthFlowReadsItsSourcesOnceForAllCollectors() = runTest {
        var restartReads = 0
        var serviceReads = 0
        val shared = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            restarts = { _, _ ->
                restartReads++
                emptyList()
            },
            simServices = { _, _ ->
                serviceReads++
                emptyList()
            },
            shareScope = backgroundScope,
        )
        BridgeHealthSources.report(registry, up)

        // Status, the Status banner, Health, the Health banner and Settings collect at the same time.
        val jobs = List(COLLECTORS) { backgroundScope.launch { shared.health().collect {} } }
        runCurrent()

        assertThat(restartReads).isEqualTo(1)
        assertThat(serviceReads).isEqualTo(1)
        // The light monitoring flow reads no source at all.
        assertThat(shared.monitoring().first()).isEqualTo(MonitoringState.LIVE)
        assertThat(restartReads).isEqualTo(1)
        assertThat(serviceReads).isEqualTo(1)
        jobs.forEach { it.cancel() }
    }

    @Test
    fun aFailureInTheSharedHealthFlowDoesNotFreezeItForTheRestOfTheProcess() = runTest {
        var fail = true
        val shared = RegistryHealthFeed(
            registry = registry,
            // The clock is read while the status is built: a failure there is not caught upstream.
            wallMs = { if (fail) error("The clock failed.") else now },
            zone = { ZoneOffset.UTC },
            shareScope = backgroundScope,
        )
        BridgeHealthSources.report(registry, up)

        val seen = mutableListOf<HealthStatus>()
        val first = backgroundScope.launch { shared.health().collect { seen += it } }
        runCurrent()
        // The failure ends that collection (logged); the sharing coroutine stays alive.
        assertThat(seen).isEmpty()
        first.cancel()
        advanceTimeBy(RegistryHealthFeed.SHARE_STOP_MS + 1)
        runCurrent()

        // The next opening collects again and gets a status.
        fail = false
        val second = backgroundScope.launch { shared.health().collect { seen += it } }
        runCurrent()
        assertThat(seen.map { it.monitoring }).containsExactly(MonitoringState.LIVE)
        second.cancel()
    }

    @Test
    fun theSharedHealthFlowStopsAfterTheLastCollectorAndReadsAgainOnTheNextOpening() = runTest {
        var restartReads = 0
        val shared = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            restarts = { _, _ ->
                restartReads++
                emptyList()
            },
            shareScope = backgroundScope,
        )

        val first = backgroundScope.launch { shared.health().collect {} }
        runCurrent()
        first.cancel()
        // Past the stop time: the shared collection ends.
        advanceTimeBy(RegistryHealthFeed.SHARE_STOP_MS + 1)
        runCurrent()

        val second = backgroundScope.launch { shared.health().collect {} }
        runCurrent()
        assertThat(restartReads).isEqualTo(2)
        second.cancel()
    }

    @Test
    fun aFailedRestartReadGivesNoRestartsAndNoCrash() = runTest {
        val failing = RegistryHealthFeed(registry, { now }, { ZoneOffset.UTC }, restarts = { _, _ -> error("db") })

        assertThat(failing.health().first().restarts).isEmpty()
    }

    @Test
    fun storedRestartRowsBecomeRestartsInTimeOrder() {
        val rows = listOf(ModemRestartRow(tsMs = 9_000), ModemRestartRow(tsMs = 4_000), ModemRestartRow(tsMs = -1))

        val restarts = HealthWiringModule.restartsOf(rows)

        assertThat(restarts).containsExactly(ModemRestart(4_000, 0), ModemRestart(9_000, 0)).inOrder()
    }

    @Test
    fun aStoredRestartReasonBecomesTheCauseAndABlankReasonDoesNot() {
        val rows = listOf(
            ModemRestartRow(tsMs = 1_000, reason = " mss crashed, crash dump "),
            ModemRestartRow(tsMs = 2_000, reason = "  "),
            ModemRestartRow(tsMs = 3_000, reason = null),
        )

        val restarts = HealthWiringModule.restartsOf(rows)

        assertThat(restarts.map { it.cause }).containsExactly("mss crashed, crash dump", null, null).inOrder()
    }

    @Test
    fun coverageCountsOnlyRecordedLiveTimeAsSeen() = runTest {
        feed.start(backgroundScope + UnconfinedTestDispatcher(testScheduler))
        BridgeHealthSources.report(registry, up)
        now = DAY_START + 3 * HOUR
        BridgeHealthSources.report(registry, BridgeAvailability(BridgeAvailabilityState.DOWN))
        now = DAY_START + 4 * HOUR

        val coverage = feed.coverage(DAY, DAY).first()

        assertThat(coverage.seenMs).isEqualTo(2 * HOUR)
        // Before the record started and after the modem data stopped: blind. The future: neither.
        assertThat(coverage.blindSpans).containsExactly(
            TimeSpan(DAY_START, DAY_START + HOUR),
            TimeSpan(DAY_START + 3 * HOUR, DAY_START + 4 * HOUR),
        ).inOrder()
    }

    @Test
    fun theStoredSeenTimeIsReadInFullOnceAndThenOnlyItsNewestPart() = runTest {
        val asked = ArrayList<Pair<Long, Long>>()
        val counting = RegistryHealthFeed(
            registry,
            { now },
            { ZoneOffset.UTC },
            refreshOn = flowOf(Unit, Unit),
            seenHistory = { from, to ->
                asked += from to to
                // Time moves on with each read, so each coverage differs from the one before.
                now += 60_000L
                listOf(TimeSpan(from, to))
            },
        )

        val coverages = counting.coverage(DAY, DAY).take(3).toList()

        assertThat(coverages).hasSize(3)
        assertThat(asked[0].first).isEqualTo(DAY_START)
        // The next reads start near the end of the last one, not at the start of the range.
        assertThat(asked[1].first).isGreaterThan(DAY_START)
        assertThat(asked[2].first).isGreaterThan(asked[1].first - 1)
        // The kept spans and the new part together still count the whole read time as seen.
        assertThat(coverages.last().seenMs).isAtLeast(coverages.first().seenMs)
    }

    @Test
    fun aFailedStoredReadKeepsTheSeenTimeOfTheLastGoodRead() = runTest {
        var reads = 0
        val refresh = MutableSharedFlow<Unit>()
        val flaky = RegistryHealthFeed(
            registry,
            { now },
            { ZoneOffset.UTC },
            refreshOn = refresh,
            seenHistory = { from, to ->
                reads++
                if (reads > 1) {
                    // Time moves on, so the coverage differs, and the read fails.
                    now += 60_000L
                    error("store closed")
                }
                listOf(TimeSpan(from, to))
            },
        )

        val coverages = mutableListOf<Coverage>()
        backgroundScope.launch { flaky.coverage(DAY, DAY).collect { coverages += it } }
        runCurrent()
        assertThat(coverages).hasSize(1)

        // Each refresh event reads again and the read fails. The first failed read moves the clock,
        // so the second refresh gives a coverage that differs from the first.
        refresh.emit(Unit)
        runCurrent()
        refresh.emit(Unit)
        runCurrent()

        assertThat(coverages).hasSize(2)
        assertThat(coverages[0].seenMs).isEqualTo(HOUR)
        // The failed read keeps the spans of the good one: seen time never turns into blind time.
        assertThat(coverages[1].seenMs).isEqualTo(HOUR)
    }

    @Test
    fun overlappingAndUnorderedSeenSpansAreMergedAndNeverThrow() {
        // Stored seen time and the in-memory record overlap (the cache adds a re-read tail), arrive out
        // of order, nest, touch, and the open span starts inside a closed one.
        val seen = RegistryHealthFeed.SeenTimeline(
            closed = listOf(
                TimeSpan(DAY_START + 5 * HOUR, DAY_START + 7 * HOUR),
                TimeSpan(DAY_START + HOUR, DAY_START + 3 * HOUR),
                TimeSpan(DAY_START + 2 * HOUR, DAY_START + 4 * HOUR),
                TimeSpan(DAY_START + 2 * HOUR, DAY_START + 2 * HOUR + 1),
                TimeSpan(DAY_START + 4 * HOUR, DAY_START + 4 * HOUR + HOUR / 2),
            ),
            openSinceMs = DAY_START + 6 * HOUR,
        )

        val coverage = RegistryHealthFeed.coverageOf(DAY, DAY, seen, DAY_START + 8 * HOUR, ZoneOffset.UTC)

        // Seen: 01:00-04:30 and 05:00-08:00. Blind: 00:00-01:00 and 04:30-05:00, in order, no overlap.
        assertThat(coverage.seenMs).isEqualTo(3 * HOUR + HOUR / 2 + 3 * HOUR)
        assertThat(coverage.blindSpans).containsExactly(
            TimeSpan(DAY_START, DAY_START + HOUR),
            TimeSpan(DAY_START + 4 * HOUR + HOUR / 2, DAY_START + 5 * HOUR),
        ).inOrder()
        assertThat(coverage.seenMs + coverage.blindMs).isEqualTo(coverage.measuredToMs - coverage.measuredFromMs)
    }

    @Test
    fun overlappingStoredAndRecordedSeenTimeGivesACoverageThroughTheFeed() = runTest {
        // The store reads back the same time that the feed recorded in memory: the merge keeps one copy.
        BridgeHealthSources.report(registry, up)
        val overlapping = RegistryHealthFeed(
            registry = registry,
            wallMs = { now },
            zone = { ZoneOffset.UTC },
            seenHistory = { _, _ -> listOf(TimeSpan(DAY_START, DAY_START + HOUR), TimeSpan(DAY_START + HOUR / 2, now)) },
        )
        overlapping.onSeen(false)
        overlapping.onSeen(true)

        val coverage = overlapping.coverage(DAY, DAY).first()

        assertThat(coverage.blindSpans).isEmpty()
        assertThat(coverage.seenMs).isEqualTo(now - DAY_START)
    }

    @Test
    fun anOpenSeenSpanCountsUpToNow() {
        val seen = RegistryHealthFeed.SeenTimeline(openSinceMs = DAY_START + HOUR)

        val coverage = RegistryHealthFeed.coverageOf(DAY, DAY, seen, DAY_START + 2 * HOUR, ZoneOffset.UTC)

        assertThat(coverage.seenMs).isEqualTo(HOUR)
        assertThat(coverage.blindSpans).containsExactly(TimeSpan(DAY_START, DAY_START + HOUR))
    }

    @Test
    fun timeBeforeTheInstallIsNeitherSeenNorBlind() {
        val seen = RegistryHealthFeed.SeenTimeline(openSinceMs = DAY_START + 3 * HOUR)

        val coverage = RegistryHealthFeed.coverageOf(
            DAY,
            DAY,
            seen,
            DAY_START + 5 * HOUR,
            ZoneOffset.UTC,
            sinceMs = DAY_START + 2 * HOUR,
        )

        assertThat(coverage.seenMs).isEqualTo(2 * HOUR)
        assertThat(coverage.blindSpans).containsExactly(TimeSpan(DAY_START + 2 * HOUR, DAY_START + 3 * HOUR))
        // The measured window starts at the install and ends now, so the UI can mark the rest unknown.
        assertThat(coverage.measuredFromMs).isEqualTo(DAY_START + 2 * HOUR)
        assertThat(coverage.measuredToMs).isEqualTo(DAY_START + 5 * HOUR)
    }

    @Test
    fun anInstallInTheFutureOfTheRangeGivesNoCoverage() {
        val coverage = RegistryHealthFeed.coverageOf(
            DAY,
            DAY,
            RegistryHealthFeed.SeenTimeline(),
            DAY_START + 5 * HOUR,
            ZoneOffset.UTC,
            sinceMs = DAY_START + 9 * HOUR,
        )

        assertThat(coverage.seenMs).isEqualTo(0L)
        assertThat(coverage.blindSpans).isEmpty()
        assertThat(coverage.measuredToMs).isEqualTo(coverage.measuredFromMs)
    }

    @Test
    fun aRangeInTheFutureIsNeitherSeenNorBlind() {
        val coverage = RegistryHealthFeed.coverageOf(
            DAY.plusDays(1),
            DAY.plusDays(2),
            RegistryHealthFeed.SeenTimeline(),
            DAY_START + HOUR,
            ZoneOffset.UTC,
        )

        assertThat(coverage.seenMs).isEqualTo(0L)
        assertThat(coverage.blindSpans).isEmpty()
    }

    @Test
    fun anInvalidRangeThrowsAtOnce() {
        assertFailsWith<IllegalArgumentException> { feed.coverage(DAY, DAY.minusDays(1)) }
    }

    @Test
    fun theStartRunsOnce() = runTest {
        val scope = backgroundScope + UnconfinedTestDispatcher(testScheduler)

        assertThat(feed.start(scope)).isNotNull()
        assertThat(feed.start(scope)).isNull()
    }

    private fun availability(status: AvailabilityStatus) =
        Availability(status, "cap_reason", requiredLevel = null, confidence = AvailabilityConfidence.DECLARED)

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 1, 15)
        val DAY_START: Long = DAY.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        const val HOUR: Long = 3_600_000L
        const val COLLECTORS: Int = 5
    }
}
