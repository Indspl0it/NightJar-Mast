package dev.nightjar.mast.alerts.actions

import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.content.IncidentRuleCards
import dev.nightjar.mast.alerts.content.TextRef
import dev.nightjar.mast.alerts.route.RouteAction
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AlertActionsTest {

    private val id = IncidentId(42)
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    @Test
    fun alertTapsOpenTheIncidentWithTimelineThenStatusBelowIt() {
        for (kind in listOf(AlertTapKind.LIKELY_ATTACK, AlertTapKind.WORTH_A_LOOK, AlertTapKind.BACK_TO_NORMAL)) {
            val target = AlertActions.tap(kind, id)

            assertThat(target.route).isEqualTo(Route.Incident(42))
            assertThat(target.backstack).isEqualTo(RouteBackstack.TIMELINE)
            assertThat(target.action).isEqualTo(RouteAction.OPEN)
        }
    }

    @Test
    fun theDigestOpensTheTimelineOfItsDay() {
        val target = AlertActions.digest(LocalDate.of(2026, 11, 22))

        assertThat(target.route).isEqualTo(Route.Timeline(day = "2026-11-22", range = RouteRanges.DAY))
        assertThat(target.backstack).isEqualTo(RouteBackstack.NONE)
        assertThat(AlertActions.tap(AlertTapKind.DIGEST, id).route).isEqualTo(Route.Timeline())
    }

    @Test
    fun aLikelyAttackOffersLockDownForItsSimOverTheIncident() {
        val button = AlertActions.buttons(Verdict.LIKELY_ATTACK, IncidentType.FORCED_2G, id, sim1).single()

        assertThat(button.action).isEqualTo(RouteAction.LOCKDOWN)
        assertThat(button.label).isEqualTo(TextRef("alert_action_lockdown_sim", listOf("2")))
        assertThat(button.sheet).isEqualTo(Route.LockdownSheet(1))
        assertThat(button.over).isEqualTo(Route.Incident(42))
        assertThat(button.backstack).isEqualTo(RouteBackstack.TIMELINE)
    }

    @Test
    fun aDeviceWideLikelyAttackOffersLockDownForAllSims() {
        val button = AlertActions.buttons(Verdict.LIKELY_ATTACK, IncidentType.DEVICE_INTEGRITY, id, SimSlot.DEVICE).single()

        assertThat(button.sheet).isEqualTo(Route.LockdownSheet(null))
        assertThat(button.label).isEqualTo(TextRef("alert_action_lockdown"))
    }

    @Test
    fun aWorthALookOffersMarkUntrustedAsAShieldSheetForACellType() {
        val button = AlertActions.buttons(Verdict.WORTH_A_LOOK, IncidentType.FORCED_2G, id, sim0).single()

        assertThat(button.action).isEqualTo(RouteAction.DEFAULT_ACTION)
        assertThat(button.sheet).isEqualTo(Route.ShieldSheet("avoid_suspect_cell", 0))
        assertThat(button.label).isEqualTo(TextRef("alert_action_avoid_suspect_cell"))
        assertThat(button.label).isEqualTo(IncidentRuleCards.of(IncidentType.FORCED_2G).action.label)
        assertThat(button.over).isEqualTo(Route.Incident(42))
    }

    @Test
    fun theButtonTextIsTheTextOfThePrimaryActionOfTheTypeAndVerdict() {
        for (type in IncidentType.entries) {
            for (verdict in listOf(Verdict.LIKELY_ATTACK, Verdict.WORTH_A_LOOK)) {
                val button = AlertActions.buttons(verdict, type, id, sim0).firstOrNull() ?: continue
                assertThat(button.label).isEqualTo(IncidentRuleCards.primaryAction(type, verdict, sim0).label)
            }
        }
    }

    @Test
    fun everyProtectiveRuleCardGivesAShieldSheetForItsFeature() {
        for (type in IncidentType.entries) {
            val card = IncidentRuleCards.of(type).action
            val buttons = AlertActions.buttons(Verdict.WORTH_A_LOOK, type, id, sim0)
            if (card.featureId == IncidentRuleCards.REVIEW_FEATURE) {
                assertThat(buttons).isEmpty()
            } else {
                assertThat(buttons.single().sheet).isEqualTo(Route.ShieldSheet(card.featureId, 0))
            }
        }
    }

    @Test
    fun aSimSettingIncidentGetsNoCellButton() {
        // The card of the type marks a cell. A SIM that sends its identity in clear has no cell.
        val withoutReasons = AlertActions.buttons(Verdict.WORTH_A_LOOK, IncidentType.SIM_ID_REQUESTED, id, sim0)
        val simSetting = AlertActions.buttons(
            Verdict.WORTH_A_LOOK,
            IncidentType.SIM_ID_REQUESTED,
            id,
            sim0,
            listOf(IncidentRuleCards.SUCI_CLEAR_REASON),
        )

        assertThat(withoutReasons).hasSize(1)
        assertThat(withoutReasons.single().sheet).isEqualTo(Route.ShieldSheet("avoid_suspect_cell", 0))
        assertThat(simSetting).isEmpty()
    }

    @Test
    fun aSimSettingReasonNextToAnotherReasonKeepsTheCellButton() {
        val mixed = AlertActions.buttons(
            Verdict.WORTH_A_LOOK,
            IncidentType.SIM_ID_REQUESTED,
            id,
            sim0,
            listOf(IncidentRuleCards.SUCI_CLEAR_REASON, "identity_request_burst"),
        )

        assertThat(mixed.single().sheet).isEqualTo(Route.ShieldSheet("avoid_suspect_cell", 0))
    }

    @Test
    fun theReasonsDoNotChangeTheLockdownButton() {
        val button = AlertActions.buttons(
            Verdict.LIKELY_ATTACK,
            IncidentType.SIM_ID_REQUESTED,
            id,
            sim0,
            listOf(IncidentRuleCards.SUCI_CLEAR_REASON),
        ).single()

        assertThat(button.sheet).isEqualTo(Route.LockdownSheet(0))
    }

    @Test
    fun anInfoVerdictOffersNoButton() {
        assertThat(AlertActions.buttons(Verdict.INFO, IncidentType.NETWORK_DOWNGRADED, id, sim0)).isEmpty()
    }

    @Test
    fun theButtonIntentOnlyOpensTheSheetAndIsImmutableAndExplicit() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val button = AlertActions.buttons(Verdict.LIKELY_ATTACK, IncidentType.FORCED_2G, id, sim0).single()

        val pending = AlertActions.pending(context, button.target, id)

        assertThat(shadowOf(pending).flags and PendingIntent.FLAG_IMMUTABLE).isNotEqualTo(0)
        val intent = shadowOf(pending).savedIntent
        assertThat(intent.action).isEqualTo(RouteIntents.ACTION_OPEN_ROUTE)
        assertThat(intent.`package`).isEqualTo(context.packageName)
        assertThat(RouteIntents.decodeRoute(intent.getStringExtra(RouteIntents.EXTRA_ROUTE))).isEqualTo(Route.LockdownSheet(0))
        assertThat(intent.getStringExtra(RouteIntents.EXTRA_BACKSTACK)).isEqualTo("timeline")
        assertThat(shadowOf(pending).requestCode).isEqualTo(RouteIntents.requestCode(42, RouteAction.LOCKDOWN))
    }
}
