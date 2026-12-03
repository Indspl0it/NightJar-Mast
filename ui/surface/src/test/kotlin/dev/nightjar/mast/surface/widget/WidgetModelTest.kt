package dev.nightjar.mast.ui.surface.widget

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.SurfaceSim
import dev.nightjar.mast.ui.surface.tile.SurfaceSubtitle
import dev.nightjar.mast.ui.surface.tile.TileIcon
import dev.nightjar.mast.ui.surface.tile.TileWord
import dev.nightjar.mast.ui.surface.tile.surfaceState
import nightjar.contract.v1.NetType
import org.junit.Test

class WidgetModelTest {

    @Test
    fun noStateGivesTheNotKnownForm() {
        val model = WidgetModel.from(null)

        assertThat(model).isEqualTo(WidgetModel.UNKNOWN)
        assertThat(model.icon).isEqualTo(TileIcon.UNKNOWN)
        assertThat(model.sims).isEmpty()
    }

    @Test
    fun aLiveClearStateShowsTheCircleAndOneRowPerSimInSlotOrder() {
        val state = surfaceState(
            sims = listOf(
                SurfaceSim(SimSlot(1), NetType.NET_TYPE_GSM, null),
                SurfaceSim(SimSlot(0), NetType.NET_TYPE_NR_SA, null),
            ),
        )

        val model = WidgetModel.from(state)

        assertThat(model.icon to model.word).isEqualTo(TileIcon.CIRCLE to TileWord.ALL_CLEAR)
        assertThat(model.health).isEqualTo(WidgetHealth.LIVE)
        assertThat(model.sims).containsExactly(
            WidgetSim(0, WidgetNet.FIVE_G, TileIcon.CIRCLE, TileWord.ALL_CLEAR),
            WidgetSim(1, WidgetNet.TWO_G, TileIcon.CIRCLE, TileWord.ALL_CLEAR),
        ).inOrder()
    }

    @Test
    fun eachSimRowShowsItsOwnVerdict() {
        val state = surfaceState(
            shape = SurfaceShape.BURST,
            verdict = Verdict.LIKELY_ATTACK,
            sims = listOf(
                SurfaceSim(SimSlot(0), NetType.NET_TYPE_GSM, Verdict.LIKELY_ATTACK),
                SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, Verdict.INFO),
                SurfaceSim(SimSlot(2), NetType.NET_TYPE_LTE, null),
            ),
        )

        val sims = WidgetModel.from(state).sims

        assertThat(sims[0].icon to sims[0].word).isEqualTo(TileIcon.BURST to TileWord.LIKELY_ATTACK)
        assertThat(sims[1].icon to sims[1].word).isEqualTo(TileIcon.TRIANGLE to TileWord.INFO)
        // No incident on this SIM, but the whole verdict is not a live all clear: never a circle.
        assertThat(sims[2].icon to sims[2].word).isEqualTo(TileIcon.UNKNOWN to TileWord.NOT_KNOWN)
    }

    @Test
    fun aSimWithNoIncidentIsNeverACircleWithoutLiveMonitoring() {
        val model = WidgetModel.from(surfaceState(health = MonitoringState.BLIND))

        assertThat(model.icon).isEqualTo(TileIcon.UNKNOWN)
        assertThat(model.sims.map { it.icon }.toSet()).containsExactly(TileIcon.UNKNOWN)
        assertThat(model.health).isEqualTo(WidgetHealth.BLIND)
    }

    @Test
    fun theHealthChipFollowsMonitoring() {
        assertThat(WidgetModel.from(surfaceState(monitoring = false)).health).isEqualTo(WidgetHealth.NOT_KNOWN)
        assertThat(WidgetModel.from(surfaceState(monitoring = null)).health).isEqualTo(WidgetHealth.NOT_KNOWN)
        assertThat(WidgetModel.from(surfaceState(health = MonitoringState.DEGRADED)).health).isEqualTo(WidgetHealth.LIMITED)
        assertThat(WidgetModel.from(surfaceState(health = MonitoringState.STARTING)).health).isEqualTo(WidgetHealth.STARTING)
        assertThat(WidgetModel.from(surfaceState(health = null)).health).isEqualTo(WidgetHealth.NOT_KNOWN)
    }

    @Test
    fun everyNetworkTypeHasAName() {
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_NR_NSA)).isEqualTo(WidgetNet.FIVE_G)
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_UMTS)).isEqualTo(WidgetNet.THREE_G)
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_NTN_NR)).isEqualTo(WidgetNet.SATELLITE)
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_IWLAN)).isEqualTo(WidgetNet.WIFI_CALLING)
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_NONE)).isEqualTo(WidgetNet.NO_SERVICE)
        assertThat(WidgetModel.netOf(NetType.NET_TYPE_UNSPECIFIED)).isEqualTo(WidgetNet.NOT_KNOWN)
        assertThat(WidgetModel.netOf(null)).isEqualTo(WidgetNet.NOT_KNOWN)
    }

    @Test
    fun theVerdictKeyChangesOnlyWithTheVerdict() {
        val clear = WidgetModel.from(surfaceState())
        val otherNetwork = WidgetModel.from(surfaceState(sims = emptyList()))
        val attack = WidgetModel.from(surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK))

        assertThat(otherNetwork.verdictKey).isEqualTo(clear.verdictKey)
        assertThat(attack.verdictKey).isNotEqualTo(clear.verdictKey)
    }

    @Test
    fun theBandLevelAndCheckedMinuteComeFromTheState() {
        val state = surfaceState(
            sims = listOf(SurfaceSim(SimSlot(0), NetType.NET_TYPE_NR_SA, null, band = " n78 ")),
            checkedAtMillis = 14L * 60_000L + 59_999L,
        )

        val model = WidgetModel.from(state)

        assertThat(model.sims.single().band).isEqualTo("n78")
        assertThat(model.level).isEqualTo(Level.GUARD)
        assertThat(model.checkedMinute).isEqualTo(14L)
    }

    @Test
    fun aBlankBandAndAMissingCheckTimeStayNull() {
        val state = surfaceState(sims = listOf(SurfaceSim(SimSlot(0), NetType.NET_TYPE_LTE, null, band = "  ")))

        val model = WidgetModel.from(state)

        assertThat(model.sims.single().band).isNull()
        assertThat(model.checkedMinute).isNull()
    }

    @Test
    fun aChangeInsideOneMinuteDoesNotChangeTheModel() {
        val a = WidgetModel.from(surfaceState(checkedAtMillis = 120_000L))
        val b = WidgetModel.from(surfaceState(checkedAtMillis = 179_999L))
        val c = WidgetModel.from(surfaceState(checkedAtMillis = 180_000L))

        assertThat(a).isEqualTo(b)
        assertThat(a).isNotEqualTo(c)
    }

    @Test
    fun lockdownShowsTheLockdownLevel() {
        val model = WidgetModel.from(
            surfaceState(lockdown = true, level = Level.WATCH, subtitle = SurfaceSubtitle.LOCKDOWN_ON),
        )

        assertThat(model.level).isEqualTo(Level.LOCKDOWN)
    }
}
