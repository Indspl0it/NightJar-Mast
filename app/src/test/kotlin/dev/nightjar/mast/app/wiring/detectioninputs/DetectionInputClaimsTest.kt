package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.capability.probeProvider
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.StoreHealth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class DetectionInputClaimsTest {

    private val ctx = ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null)

    @Test
    fun everyClaimedCapabilityIsInTheCatalog() {
        val ids = listOf(
            ContextClaims.JOURNAL, ContextClaims.OWN_NET_TYPE_CHANGE, ContextClaims.TWO_G_LEARNED,
            ContextClaims.DUAL_SIM, ContextClaims.CELL_HISTORY, ContextClaims.COUNTRY_PROFILE, ContextClaims.TRUSTED_WIFI,
            AppInputClaims.CALL_STATE, AppInputClaims.POSITION,
        )
        ids.forEach { assertThat(it in CapabilityCatalog).isTrue() }
    }

    @Test
    fun storeBackedClaimsFollowTheDatabaseState() {
        val id = ContextClaims.JOURNAL
        assertThat(ContextClaims.storeBacked(id, StoreHealth.State.OPEN).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ContextClaims.storeBacked(id, StoreHealth.State.RECOVERING).status).isEqualTo(AvailabilityStatus.DEGRADED)
        assertThat(ContextClaims.storeBacked(id, StoreHealth.State.CORRUPT).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(ContextClaims.storeBacked(id, StoreHealth.State.OPEN).confidence).isEqualTo(AvailabilityConfidence.PROBED)
    }

    @Test
    fun learnedTwoGNeedsLocationUseForTheFullClaim() {
        assertThat(ContextClaims.twoGLearned(StoreHealth.State.OPEN, true).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ContextClaims.twoGLearned(StoreHealth.State.OPEN, false).status).isEqualTo(AvailabilityStatus.DEGRADED)
        assertThat(ContextClaims.twoGLearned(StoreHealth.State.CORRUPT, true).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
    }

    @Test
    fun dualSimNeedsTwoActiveSubscriptions() {
        assertThat(ContextClaims.dualSim(2).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ContextClaims.dualSim(1).status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(ContextClaims.dualSim(null).status).isEqualTo(AvailabilityStatus.NEEDS_PERMISSION)
    }

    @Test
    fun callStateIsDegradedWithThePhonePermission() {
        assertThat(AppInputClaims.callState(true).status).isEqualTo(AvailabilityStatus.DEGRADED)
        assertThat(AppInputClaims.callState(false).status).isEqualTo(AvailabilityStatus.NEEDS_PERMISSION)
    }

    @Test
    fun positionFollowsTheUserSettingFirstThenThePermission() {
        assertThat(AppInputClaims.position(useLocation = false, locationPermission = true).status)
            .isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(AppInputClaims.position(useLocation = true, locationPermission = false).status)
            .isEqualTo(AvailabilityStatus.NEEDS_PERMISSION)
        assertThat(AppInputClaims.position(useLocation = true, locationPermission = true).status)
            .isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun aCheckThatThrowsIsNotVerifiedAndTheOthersStillRun() = runTest {
        val good = CapabilityId("ctx.journal")
        val bad = CapabilityId("ctx.two_g_learned")
        val provider = ClaimProvider(
            pluginId = "test_claims",
            backendId = "test",
            claims = listOf(
                Claim(bad) { throw IllegalStateException("broken") },
                Claim(good) { probed(good, AvailabilityStatus.AVAILABLE) },
            ),
        )

        val result = provider.probe(ctx)

        assertThat(result.getValue(bad).status).isEqualTo(AvailabilityStatus.UNVERIFIED)
        assertThat(result.getValue(good).status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(provider.meta.provides).containsExactly(bad, good)
    }

    @Test
    fun claimsMakeTheCapabilitiesUsableInTheRegistryAtLevelOne() = runTest {
        val provider = ClaimProvider(
            pluginId = "core_context",
            backendId = "core",
            claims = listOf(
                Claim(ContextClaims.JOURNAL) { ContextClaims.storeBacked(ContextClaims.JOURNAL, StoreHealth.State.OPEN) },
                Claim(ContextClaims.COUNTRY_PROFILE) { ContextClaims.countryProfile() },
            ),
        )
        val registry = CapabilityRegistry()
        registry.setInstallState(InstallState(level = InstallLevel.L1, hookLoaded = false))

        registry.putProvider(probeProvider(provider.meta, ProviderKind.BACKEND, 5.seconds) { provider.probe(ctx) })

        assertThat(registry[ContextClaims.JOURNAL]?.availability?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(registry[ContextClaims.COUNTRY_PROFILE]?.availability?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun providerWithoutEventsWaitsAndReportsItsRunState() = runTest {
        val provider = ClaimProvider("test_claims", "test", emptyList())
        val got = mutableListOf<NormalizedEvent>()
        val job = launch { provider.events().collect { got += it } }

        provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
        runCurrent()

        assertThat(provider.health.value.state).isEqualTo(ProviderHealth.State.RUNNING)
        assertThat(job.isActive).isTrue()
        assertThat(got).isEmpty()
        job.cancel()
    }

    @Test
    fun eachNewFreshFixGivesOnePositionEvent() = runTest {
        val now = 1_700_000_000_000L
        val fix = LocationFixRow(id = 1, tsMs = now - 1_000L, lat = 1.25, lon = 2.5, accM = 8.4, provider = "gps", moving = false)
        val stale = fix.copy(id = 2, tsMs = now - AppInputClaims.MAX_FIX_AGE_MS - 1)
        val latest = MutableStateFlow<LocationFixRow?>(null)
        val events = mutableListOf<NormalizedEvent>()
        val job = launch {
            AppInputClaims.positionEvents(latest, wallMs = { now }, elapsedNs = { 3_600_000_000_000L }).toList(events)
        }

        latest.value = fix
        runCurrent()
        latest.value = fix.copy()
        runCurrent()
        latest.value = stale
        runCurrent()

        assertThat(events).hasSize(1)
        val event = events.single()
        assertThat(event.source).isEqualTo(Source.SOURCE_APP)
        assertThat(event.ts_wall_ms).isEqualTo(fix.tsMs)
        assertThat(event.ts_elapsed_ns).isEqualTo(3_600_000_000_000L - 1_000_000_000L)
        assertThat(event.position_observed?.provider).isEqualTo(PositionObserved.Provider.PROVIDER_GNSS)
        assertThat(event.position_observed?.lat_e7).isEqualTo(12_500_000)
        assertThat(event.position_observed?.lon_e7).isEqualTo(25_000_000)
        assertThat(event.position_observed?.accuracy_m).isEqualTo(8)
        job.cancel()
    }

    @Test
    fun anInvalidFixIsNotSent() {
        val counter = AppInputClaims.SequenceCounter()
        val bad = LocationFixRow(id = 1, tsMs = 1_000L, lat = Double.NaN, lon = 1.0, provider = "gps", moving = false)

        assertThat(AppInputClaims.positionEvent(bad, 2_000L, 10_000_000_000L, counter)).isNull()
    }

    @Test
    fun sequenceNumbersNeverGoBack() {
        val counter = AppInputClaims.SequenceCounter()
        val first = counter.next(2_000L)
        val earlier = counter.next(1_000L)

        assertThat(earlier).isGreaterThan(first)
    }
}
