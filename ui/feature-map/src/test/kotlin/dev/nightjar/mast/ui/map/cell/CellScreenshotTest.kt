package dev.nightjar.mast.ui.map.cell

import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.map.tower.LinkedIncident
import dev.nightjar.mast.ui.map.tower.TowerIdentifiers
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TowerUseItem
import dev.nightjar.mast.ui.map.tower.TrustRow
import dev.nightjar.mast.ui.map.tower.TrustSave
import java.time.ZoneOffset
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every state of the cell screen, dark and light, with a fixed clock, zone and locale. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class CellScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    // Saturday 2026-11-21 14:00 UTC.
    private val now = 1_795_269_600_000L
    private val day = 86_400_000L
    private val hour = 3_600_000L

    private fun use(daysAgo: Int, hours: Long, sim: Int = 0, net: NetType = NetType.NET_TYPE_NR_SA) =
        TowerUseItem(sim, now - daysAgo * day - hours * hour, now - daysAgo * day, net)

    private val manyUses = listOf(13, 12, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1, 0).mapIndexed { i, d -> use(d, 6L + (i % 5) * 4L) }

    private fun passes(distance: CheckResult = CheckResult.NOT_CHECKED, on5g: Boolean = true) = TrustCheckKind.entries.map {
        if (it == TrustCheckKind.DISTANCE) TrustRow(it, distance, notMeasuredOn5g = on5g) else TrustRow(it, CheckResult.PASS)
    }

    private val known = TowerUiState.Ready(
        cellKey = "nr:001-01:1201:31205",
        trusted = true,
        isNew = false,
        placeName = "Indiranagar",
        checks = passes(),
        linkedIncident = null,
        uses = manyUses,
        claimedMetres = null,
        measuredMetres = null,
        identifiers = TowerIdentifiers(NetType.NET_TYPE_NR_SA, "001-01", 1201L, 31205L, 641280, 211, null, now - 27 * day),
        trustSave = TrustSave.IDLE,
        nowMs = now,
        position = MapPosition(12.97, 77.64),
        uncertaintyM = 400,
        lastSeenMs = now - 60_000L,
    )

    private val newCell = known.copy(
        trusted = false,
        isNew = true,
        checks = passes(distance = CheckResult.PASS, on5g = false),
        uses = listOf(use(0, 1, net = NetType.NET_TYPE_LTE)),
        identifiers = known.identifiers.copy(netType = NetType.NET_TYPE_LTE, firstSeenMs = now - hour),
        lastSeenMs = now - 2 * hour,
    )

    private val untrusted = known.copy(
        cellKey = "gsm:001-01:1234:50117",
        trusted = false,
        isNew = true,
        checks = listOf(
            TrustRow(TrustCheckKind.SEEN_BEFORE, CheckResult.FAIL),
            TrustRow(TrustCheckKind.DISTANCE, CheckResult.FAIL),
            TrustRow(TrustCheckKind.BAND, CheckResult.FAIL),
            TrustRow(TrustCheckKind.NEIGHBOURS, CheckResult.FAIL),
            TrustRow(TrustCheckKind.ENCRYPTION, CheckResult.FAIL),
        ),
        linkedIncident = 7L,
        uses = listOf(use(0, 1, net = NetType.NET_TYPE_GSM)),
        claimedMetres = 300,
        measuredMetres = 2_000,
        identifiers = TowerIdentifiers(NetType.NET_TYPE_GSM, "001-01", 1234L, 50117L, 62, 21, 2_000, now - hour),
        uncertaintyM = 1_200,
        lastSeenMs = now - 3_000_000L,
    )

    private val markedUntrusted = untrusted.copy(userUntrusted = true)
    private val markedTrusted = known.copy(userTrusted = true)
    private val notChecked = known.copy(
        trusted = false,
        checks = TrustCheckKind.entries.map { TrustRow(it, CheckResult.NOT_CHECKED) },
        uses = emptyList(),
        position = null,
        uncertaintyM = null,
        lastSeenMs = null,
        identifiers = known.identifiers.copy(firstSeenMs = null, arfcn = null, pci = null, area = null),
    )

    // The four states of the known-towers list. The days come from sightings with no position fix.
    private val stateNew = newCell.copy(state = TowerState.NEW, stateSetBy = TowerStateSetter.APP, seenDays = 2)
    private val stateKnown = known.copy(state = TowerState.KNOWN, stateSetBy = TowerStateSetter.APP, seenDays = 5)
    private val stateKnownByYou = known.copy(
        userTrusted = true,
        state = TowerState.KNOWN,
        stateSetBy = TowerStateSetter.USER,
        seenDays = 1,
    )
    private val stateSuspect = known.copy(
        trusted = false,
        state = TowerState.SUSPECT,
        stateSetBy = TowerStateSetter.APP,
        seenDays = 9,
        linkedIncident = 7L,
    )
    private val stateUntrustedByApp = untrusted.copy(
        state = TowerState.UNTRUSTED,
        stateSetBy = TowerStateSetter.APP,
        seenDays = 3,
        stateArea = AreaKey.gps(12.97, 77.64),
    )
    private val stateUntrustedByYou = untrusted.copy(
        userUntrusted = true,
        state = TowerState.UNTRUSTED,
        stateSetBy = TowerStateSetter.USER,
        seenDays = 3,
    )

    private val noActions = CellActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {})

    private val user = MapPosition(12.97, 77.62)

    private fun golden(name: String, state: TowerUiState, height: Int = 2300, user: MapPosition? = null) =
        screenshots.njScreenshot(name, height = height.dp) {
            CellScreen(state, noActions, zone = ZoneOffset.UTC, user = user)
        }

    @Test fun knownOn5g() = golden("cell_known", known)

    @Test fun markedTrustedByYou() = golden("cell_marked_trusted", markedTrusted)

    @Test fun newCell() = golden("cell_new", newCell)

    @Test fun untrustedWithFailedChecks() = golden("cell_untrusted", untrusted)

    @Test fun markedUntrusted() = golden("cell_marked_untrusted", markedUntrusted)

    @Test fun notCheckedNoPositionNoUse() = golden("cell_not_checked", notChecked, height = 1800)

    @Test fun stateNew() = golden("cell_state_new", stateNew)

    @Test fun stateKnownWithoutAPositionFix() = golden("cell_state_known", stateKnown.copy(position = null, uncertaintyM = null))

    @Test fun stateKnownByYou() = golden("cell_state_known_by_you", stateKnownByYou)

    @Test fun stateSuspect() = golden("cell_state_suspect", stateSuspect)

    @Test fun stateUntrustedByNightJar() = golden("cell_state_untrusted_by_app", stateUntrustedByApp)

    @Test fun stateUntrustedByYou() = golden("cell_state_untrusted_by_you", stateUntrustedByYou)

    @Test fun noPositionOnly() = golden("cell_no_position", known.copy(position = null, uncertaintyM = null))

    @Test fun noUseOnly() = golden("cell_no_use", known.copy(uses = emptyList()), height = 2000)

    @Test fun usedOnce() = golden("cell_used_once", known.copy(uses = listOf(use(0, 1))), height = 2300)

    @Test fun choiceSaving() = golden("cell_choice_saving", untrusted.copy(trustSave = TrustSave.SAVING))

    @Test fun choiceFailed() = golden("cell_choice_failed", untrusted.copy(trustSave = TrustSave.FAILED))

    @Test fun markedUntrustedFailedToClear() = golden("cell_marked_untrusted_failed", markedUntrusted.copy(trustSave = TrustSave.FAILED))

    /** The linked incident row with its type, verdict, SIM and end time. */
    @Test fun untrustedWithIncidentDetail() = golden(
        "cell_untrusted_incident_detail",
        untrusted.copy(
            incident = LinkedIncident(
                id = 7L,
                type = IncidentType.ENCRYPTION_OFF,
                verdict = Verdict.LIKELY_ATTACK,
                startMs = now - 7 * 60_000L,
                endMs = now - 3 * 60_000L,
                sims = listOf(0),
            ),
        ),
    )

    /** A cell that SIM 1 and SIM 2 use now, by the live serving cell. */
    @Test fun knownInUseNow() = golden("cell_known_in_use_now", known.copy(servingSims = listOf(0, 1)))

    /** The live feed says no SIM uses the cell now, although the last use was minutes ago. */
    @Test fun knownNotInUseNow() = golden("cell_known_not_in_use_now", known.copy(servingSims = emptyList()))

    /** The distance and direction from the phone show when the phone has a fix. */
    @Test fun knownWithDistanceFromPhone() = golden("cell_known_distance", known.copy(band = "n78"), user = user)

    /** An estimate never reads as a known position: it says "Estimated position" and why. */
    @Test fun positionEstimatedFromSignalTiming() = golden(
        "cell_estimated_timing",
        known.copy(positionSource = PositionSource.TIMING, uncertaintyM = 1_560),
        user = user,
    )

    @Test fun positionEstimatedFromSignalStrength() = golden(
        "cell_estimated_signal",
        known.copy(positionSource = PositionSource.SIGNAL, uncertaintyM = 900),
        user = user,
    )

    @Test fun positionEstimatedByDefaultDistance() = golden(
        "cell_estimated_default",
        known.copy(positionSource = PositionSource.DEFAULT, uncertaintyM = 1_500),
        user = user,
    )

    @Test fun loading() = golden("cell_loading", TowerUiState.Loading, height = 400)

    @Test fun unavailable() = golden("cell_unavailable", TowerUiState.Unavailable, height = 400)

    @Test fun notFound() = golden("cell_not_found", TowerUiState.NotFound, height = 400)
}
