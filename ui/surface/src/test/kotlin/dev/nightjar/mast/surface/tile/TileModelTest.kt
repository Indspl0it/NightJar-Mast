package dev.nightjar.mast.ui.surface.tile

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Assert.assertThrows
import org.junit.Test

class TileModelTest {

    @Test
    fun noStateGivesTheNotKnownFormThatOpensStatus() {
        val model = TileModel.from(null)

        assertThat(model).isEqualTo(TileModel.UNKNOWN)
        assertThat(model.active).isFalse()
        assertThat(model.icon).isEqualTo(TileIcon.UNKNOWN)
        assertThat(model.word).isEqualTo(TileWord.NOT_KNOWN)
        assertThat(model.subtitle).isEqualTo(TileSubtitle.NotKnown)
        assertThat(model.tapRoute).isEqualTo(Route.Status)
    }

    @Test
    fun liveClearStateShowsTheCircleLevelAndVerdictAndOpensLockdown() {
        val model = TileModel.from(surfaceState())

        assertThat(model.active).isTrue()
        assertThat(model.icon).isEqualTo(TileIcon.CIRCLE)
        assertThat(model.word).isEqualTo(TileWord.ALL_CLEAR)
        assertThat(model.subtitle).isEqualTo(TileSubtitle.LevelAndVerdict(Level.GUARD, TileWord.ALL_CLEAR))
        assertThat(model.tapRoute).isEqualTo(Route.LockdownSheet())
    }

    @Test
    fun theIconShapeFollowsTheVerdict() {
        val triangle = TileModel.from(surfaceState(shape = SurfaceShape.TRIANGLE, verdict = Verdict.WORTH_A_LOOK))
        val info = TileModel.from(surfaceState(shape = SurfaceShape.TRIANGLE, verdict = Verdict.INFO))
        val burst = TileModel.from(surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK))
        val unknown = TileModel.from(surfaceState(shape = SurfaceShape.UNKNOWN))

        assertThat(triangle.icon to triangle.word).isEqualTo(TileIcon.TRIANGLE to TileWord.WORTH_A_LOOK)
        assertThat(info.icon to info.word).isEqualTo(TileIcon.TRIANGLE to TileWord.INFO)
        assertThat(burst.icon to burst.word).isEqualTo(TileIcon.BURST to TileWord.LIKELY_ATTACK)
        assertThat(unknown.icon to unknown.word).isEqualTo(TileIcon.UNKNOWN to TileWord.NOT_KNOWN)
    }

    @Test
    fun noIncidentWithoutLiveMonitoringIsNeverACircle() {
        val degraded = TileModel.from(surfaceState(health = MonitoringState.DEGRADED))
        val blind = TileModel.from(surfaceState(health = MonitoringState.BLIND))
        val starting = TileModel.from(surfaceState(health = MonitoringState.STARTING))
        val healthUnknown = TileModel.from(surfaceState(health = null))
        val monitoringUnknown = TileModel.from(surfaceState(monitoring = null))

        assertThat(degraded.icon to degraded.word).isEqualTo(TileIcon.UNKNOWN to TileWord.LIMITED)
        listOf(blind, starting, healthUnknown, monitoringUnknown).forEach {
            assertThat(it.icon to it.word).isEqualTo(TileIcon.UNKNOWN to TileWord.NOT_KNOWN)
        }
    }

    @Test
    fun evidenceThatTheAppSawStaysWhenMonitoringIsNotLive() {
        val model = TileModel.from(
            surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK, health = MonitoringState.BLIND),
        )

        assertThat(model.icon).isEqualTo(TileIcon.BURST)
    }

    @Test
    fun monitoringOffMakesTheTileInactiveWithAnUnknownState() {
        val model = TileModel.from(surfaceState(monitoring = false, subtitle = SurfaceSubtitle.MONITORING_OFF))

        assertThat(model.active).isFalse()
        assertThat(model.icon).isEqualTo(TileIcon.UNKNOWN)
        assertThat(model.subtitle).isEqualTo(TileSubtitle.NotKnown)
    }

    @Test
    fun monitoringNotKnownIsInactive() {
        assertThat(TileModel.from(surfaceState(monitoring = null)).active).isFalse()
    }

    @Test
    fun lockdownShowsTheLockdownLevelAndATapOpensTheLockdownSheet() {
        val model = TileModel.from(
            surfaceState(lockdown = true, level = Level.LOCKDOWN, subtitle = SurfaceSubtitle.LOCKDOWN_ON),
        )

        assertThat(model.subtitle).isEqualTo(TileSubtitle.LevelAndVerdict(Level.LOCKDOWN, TileWord.ALL_CLEAR))
        assertThat(model.tapRoute).isEqualTo(Route.LockdownSheet())
    }

    @Test
    fun aLevelThatIsNotKnownStaysNull() {
        val model = TileModel.from(surfaceState(level = null, tier = null))

        assertThat(model.subtitle).isEqualTo(TileSubtitle.LevelAndVerdict(null, TileWord.ALL_CLEAR))
    }

    @Test
    fun followEmitsEachChangeOnce() = runTest {
        val clear = surfaceState()
        val clearOtherSims = surfaceState(sims = emptyList())
        val attack = surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK)

        TileModel.follow(flowOf(clear, clearOtherSims, attack)).test {
            assertThat(awaitItem().icon).isEqualTo(TileIcon.CIRCLE)
            assertThat(awaitItem().icon).isEqualTo(TileIcon.BURST)
            awaitComplete()
        }
    }

    @Test
    fun anErrorInTheStateGivesTheNotKnownForm() = runTest {
        val failing = flow {
            emit(surfaceState())
            error("The state source failed.")
        }

        TileModel.follow(failing).test {
            assertThat(awaitItem().icon).isEqualTo(TileIcon.CIRCLE)
            assertThat(awaitItem()).isEqualTo(TileModel.UNKNOWN)
            awaitComplete()
        }
    }

    @Test
    fun eachRouteHasItsOwnRequestCode() {
        val status = tileRequestCode(Route.Status)
        val lockdown = tileRequestCode(Route.LockdownSheet())

        assertThat(status).isNotEqualTo(lockdown)
    }

    @Test
    fun surfaceStateRejectsInconsistentValues() {
        assertThrows(IllegalArgumentException::class.java) {
            surfaceState(shape = SurfaceShape.CIRCLE, verdict = Verdict.WORTH_A_LOOK)
        }
        assertThrows(IllegalArgumentException::class.java) {
            surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.WORTH_A_LOOK)
        }
        assertThrows(IllegalArgumentException::class.java) {
            surfaceState(shape = SurfaceShape.TRIANGLE, verdict = Verdict.LIKELY_ATTACK)
        }
        assertThrows(IllegalArgumentException::class.java) {
            surfaceState(
                sims = listOf(
                    SurfaceSim(SimSlot(0), NetType.NET_TYPE_LTE, null),
                    SurfaceSim(SimSlot(0), NetType.NET_TYPE_GSM, null),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) { SurfaceSim(SimSlot.DEVICE, null, null) }
        assertThrows(IllegalArgumentException::class.java) {
            SurfaceSim(SimSlot(0), NetType.NET_TYPE_UNSPECIFIED, null)
        }
    }

    @Test
    fun simsInOrderSortsBySlot() {
        val state = surfaceState(
            sims = listOf(SurfaceSim(SimSlot(1), null, null), SurfaceSim(SimSlot(0), null, null)),
        )

        assertThat(state.simsInOrder.map { it.sim.index }).containsExactly(0, 1).inOrder()
    }
}
