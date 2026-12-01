package dev.nightjar.mast.policy.lockdown.here

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.triggers.place.CENTER_LAT
import dev.nightjar.mast.policy.triggers.place.CENTER_LON
import dev.nightjar.mast.policy.triggers.place.FakeProximity
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceFix
import dev.nightjar.mast.policy.triggers.place.PlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.PlacePermission
import dev.nightjar.mast.policy.triggers.place.fixAt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HereEndConditionTest {

    /** Synthetic fixes only. The satellite fix is [gps] at the current test time. */
    private class FakeLocation(val scope: TestScope) : PlaceLocationSource {
        var asked = 0
        var gps: ((Long) -> PlaceFix?)? = { atS -> fixAt(0.0, atS) }
        var refuse = false

        override suspend fun currentFix(timeoutMs: Long): PlaceFix? {
            asked++
            if (refuse) throw SecurityException("no permission")
            return gps?.invoke(scope.testScheduler.currentTime / 1_000)
        }
    }

    private class FakeController : LockdownController {
        val state = MutableStateFlow<Map<SimSlot, ActiveLockdown>>(emptyMap())
        val exited = mutableListOf<String>()
        var notSaved = false

        override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = state

        override suspend fun preview(sim: SimSlot): LockdownPreview? = null

        override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = emptyList()

        override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = emptyList()

        override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> = emptyList()

        override suspend fun placeExited(placeKey: String): List<LockdownSimResult> {
            exited += placeKey
            val targets = state.value.filter { it.value.end == LockdownEnd.HERE && it.value.placeKey == placeKey }.keys
            if (notSaved) return targets.map { LockdownSimResult(it, LockdownOutcome.NOT_SAVED, state.value[it], emptyList(), "not_saved") }
            state.value = state.value - targets
            return targets.map { LockdownSimResult(it, LockdownOutcome.STOPPED, null, emptyList()) }
        }
    }

    /** The permission as a state: it tells the end condition at each change, as the system does. */
    private class Permission(initial: Boolean = true) : PlacePermission {
        val state = MutableStateFlow(initial)

        override fun granted(): Boolean = state.value

        override fun changes(): Flow<Unit> = state.map { }
    }

    private val controller = FakeController()
    private val permission = Permission()
    private val proximity = FakeProximity()

    private fun TestScope.subject(location: PlaceLocationSource): HereEndCondition {
        val clock = object : PolicyClock {
            override fun wallMs(): Long = 1_800_000_000_000L + testScheduler.currentTime

            override fun elapsedNs(): Long = testScheduler.currentTime * 1_000_000
        }
        return HereEndCondition(location, proximity, permission, controller, clock)
    }

    private fun hereSession(key: String) = ActiveLockdown(LockdownEnd.HERE, startedMs = 0L, placeKey = key)

    @Test
    fun aGoodSatelliteFixBecomesTheAdHocPlace() = runTest {
        val location = FakeLocation(this)
        val here = subject(location)

        val result = here.check()

        assertThat(result).isInstanceOf(HereAvailability.Available::class.java)
        val key = (result as HereAvailability.Available).placeKey
        val place = checkNotNull(HereEndCondition.placeOf(key))
        assertThat(place.lat).isWithin(0.00001).of(CENTER_LAT)
        assertThat(place.lon).isWithin(0.00001).of(CENTER_LON)
        assertThat(place.radiusM).isEqualTo(Place.DEFAULT_RADIUS_M)
        assertThat(here.availability.value).isEqualTo(result)
    }

    @Test
    fun aCheckAsksOneSatelliteFix() = runTest {
        val location = FakeLocation(this)
        subject(location).check()

        assertThat(location.asked).isEqualTo(1)
    }

    @Test
    fun withoutPermissionHereIsUnavailableAndNoFixIsAsked() = runTest {
        permission.state.value = false
        val location = FakeLocation(this)

        val result = subject(location).check()

        assertThat(result).isEqualTo(HereAvailability.Unavailable(HereUnavailableReason.NO_PERMISSION))
        assertThat(location.asked).isEqualTo(0)
    }

    @Test
    fun aRefusedRequestIsReportedAsNoPermission() = runTest {
        val location = FakeLocation(this).apply { refuse = true }

        assertThat(subject(location).check()).isEqualTo(HereAvailability.Unavailable(HereUnavailableReason.NO_PERMISSION))
    }

    @Test
    fun noFixWithinTheTimeoutMakesHereUnavailable() = runTest {
        val location = FakeLocation(this).apply { gps = null }

        assertThat(subject(location).check()).isEqualTo(HereAvailability.Unavailable(HereUnavailableReason.NO_FIX))
    }

    @Test
    fun aPoorOrMadeUpFixMakesHereUnavailable() = runTest {
        val fixes = listOf(
            fixAt(0.0, 1, accuracyM = 150.0),
            fixAt(0.0, 1, accuracyM = null),
            fixAt(0.0, 1, mock = true),
        )
        for (fix in fixes) {
            val location = FakeLocation(this).apply { gps = { fix } }
            assertThat(subject(location).check()).isEqualTo(HereAvailability.Unavailable(HereUnavailableReason.POOR_FIX))
        }
    }

    @Test
    fun aFixOfExactlyOneHundredMetresCounts() = runTest {
        val location = FakeLocation(this).apply { gps = { atS -> fixAt(0.0, atS, accuracyM = 100.0) } }

        assertThat(subject(location).check()).isInstanceOf(HereAvailability.Available::class.java)
    }

    @Test
    fun theStartUsesAFreshCheckAndAsksAgainWhenItIsOld() = runTest {
        val location = FakeLocation(this)
        val here = subject(location)
        val first = here.check() as HereAvailability.Available

        assertThat(here.placeKey()).isEqualTo(first.placeKey)
        assertThat(location.asked).isEqualTo(1)

        advanceTimeBy(3 * 60_000L)
        location.gps = { atS -> fixAt(500.0, atS) }
        val second = here.placeKey()

        assertThat(location.asked).isEqualTo(2)
        assertThat(second).isNotEqualTo(first.placeKey)
    }

    @Test
    fun noPlaceKeyWhenHereIsUnavailable() = runTest {
        val location = FakeLocation(this).apply { gps = null }

        assertThat(subject(location).placeKey()).isNull()
    }

    @Test
    fun placeKeysRoundTripAlsoForNegativeCoordinates() {
        val fix = PlaceFix(lat = -33.86785, lon = -151.20732, accuracyM = 5.0, elapsedNs = 1L, wallMs = 1L, provider = "gps")
        val key = checkNotNull(HereEndCondition.keyOf(fix))

        assertThat(key).isEqualTo("here_m3386785_m15120732")
        val place = checkNotNull(HereEndCondition.placeOf(key))
        assertThat(place.lat).isWithin(0.000001).of(-33.86785)
        assertThat(place.lon).isWithin(0.000001).of(-151.20732)
    }

    @Test
    fun otherKeysAreNotHerePlaces() {
        for (key in listOf("park", "here_", "here_1_", "here_123456789_1", "here_9100000_0", "here_0_18000001", "HERE_1_1")) {
            assertThat(HereEndCondition.placeOf(key)).isNull()
        }
    }

    @Test
    fun onlyHereSessionsAreWatched() {
        val key = "here_1000000_2000000"
        val sessions = listOf(
            hereSession(key),
            hereSession(key),
            ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 0L),
            ActiveLockdown(LockdownEnd.HERE, startedMs = 0L, placeKey = "park"),
        )

        assertThat(HereEndCondition.herePlaces(sessions).map { it.id }).containsExactly(key)
    }

    @Test
    fun withNoHereLockdownNothingIsRegistered() = runTest {
        val here = subject(FakeLocation(this))
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 0L))
        runCurrent()
        advanceTimeBy(24L * 60 * 60_000)
        runCurrent()

        assertThat(proximity.registrations).isEmpty()
    }

    @Test
    fun aHereLockdownHoldsOneAlertForItsPlaceAndRemovesItWhenTheLockdownEnds() = runTest {
        val location = FakeLocation(this)
        val here = subject(location)
        val key = (here.check() as HereAvailability.Available).placeKey
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to hereSession(key))
        runCurrent()

        assertThat(proximity.registrations).containsExactly(listOf(key))
        assertThat(proximity.active).isEqualTo(1)
        // No satellite fix is asked for the watch.
        assertThat(location.asked).isEqualTo(1)

        controller.state.value = emptyMap()
        runCurrent()

        assertThat(proximity.active).isEqualTo(0)
    }

    @Test
    fun leavingThePlaceEndsTheHereLockdown() = runTest {
        val here = subject(FakeLocation(this))
        val key = (here.check() as HereAvailability.Available).placeKey
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to hereSession(key))
        runCurrent()

        proximity.send(key, entering = true)
        runCurrent()
        assertThat(controller.exited).isEmpty()

        proximity.send(key, entering = false)
        runCurrent()
        assertThat(controller.exited).containsExactly(key)
        assertThat(controller.state.value).isEmpty()
    }

    @Test
    fun withoutLocationTheHereLockdownStaysOnAndTheAlertStartsWhenThePermissionComesBack() = runTest {
        val here = subject(FakeLocation(this))
        val key = (here.check() as HereAvailability.Available).placeKey
        permission.state.value = false
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to hereSession(key))
        runCurrent()

        advanceTimeBy(2 * 60 * 60_000L)
        runCurrent()

        assertThat(proximity.registrations).isEmpty()
        assertThat(controller.exited).isEmpty()
        assertThat(controller.state.value).hasSize(1)

        permission.state.value = true
        runCurrent()

        assertThat(proximity.active).isEqualTo(1)
    }

    @Test
    fun aRefusedAlertKeepsTheLockdownOn() = runTest {
        val here = subject(FakeLocation(this))
        val key = (here.check() as HereAvailability.Available).placeKey
        proximity.refuse = true
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to hereSession(key))
        runCurrent()

        assertThat(controller.exited).isEmpty()
        assertThat(controller.state.value).hasSize(1)
    }

    @Test
    fun anExitThatCannotBeSavedIsNotRepeatedByItself() = runTest {
        val here = subject(FakeLocation(this))
        val key = (here.check() as HereAvailability.Available).placeKey
        controller.notSaved = true
        here.start(backgroundScope)
        controller.state.value = mapOf(SimSlot(0) to hereSession(key))
        runCurrent()

        proximity.send(key, entering = false)
        runCurrent()
        advanceTimeBy(60 * 60_000L)
        runCurrent()

        assertThat(controller.exited).containsExactly(key)
        assertThat(controller.state.value).hasSize(1)
    }
}
