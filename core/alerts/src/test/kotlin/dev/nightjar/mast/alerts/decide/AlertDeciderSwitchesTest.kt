package dev.nightjar.mast.alerts.decide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.alerts.decide.TestIncidents.closed
import dev.nightjar.mast.alerts.decide.TestIncidents.incident
import dev.nightjar.mast.alerts.decide.TestIncidents.opened
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.alerts.settings.AlertTogglePrefs
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentUpdate
import org.junit.Test

/** The verdict switches of the Notifications screen in the alert decider. */
class AlertDeciderSwitchesTest {

    private fun decide(update: IncidentUpdate, settings: AlertSettings, state: RateState = RateState.EMPTY): DecisionResult =
        AlertDecider.decide(update, settings, state, MuteSet.NONE, T0)

    @Test
    fun likelyAttackOffGivesNoAlertWithTheSettingReason() {
        val result = decide(opened(incident()), AlertSettings(likelyAttackNotify = false))
        val none = result.decision as Decision.NoAlert
        assertThat(none.log?.kind).isEqualTo(NotificationKind.SUPPRESSED)
        assertThat(none.log?.suppressedReason).isEqualTo(SuppressedReason.SETTING)
        assertThat(result.state.lastHeadsUpMs).isEmpty()
    }

    @Test
    fun likelyAttackOnStillGivesAHeadsUp() {
        val result = decide(opened(incident()), AlertSettings())
        assertThat((result.decision as Decision.Post).kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun worthALookDigestHoldsAtEveryFrequency() {
        AlertFrequency.entries.forEach { frequency ->
            val settings = AlertSettings(frequency = frequency, worthALookDigest = true)
            val result = decide(opened(incident(verdict = Verdict.WORTH_A_LOOK)), settings)
            val hold = result.decision as Decision.Hold
            assertThat(hold.until).isEqualTo(HoldUntil.DIGEST)
        }
    }

    @Test
    fun worthALookSilentPostsAtBalanced() {
        val result = decide(opened(incident(verdict = Verdict.WORTH_A_LOOK)), AlertSettings())
        assertThat((result.decision as Decision.Post).kind).isEqualTo(NotificationKind.SILENT)
    }

    @Test
    fun backToNormalOffRemovesTheAlertWithoutANewOne() {
        val settings = AlertSettings(backToNormalNotify = false)
        val first = decide(opened(incident()), settings)
        val close = decide(closed(incident()), settings, first.state)
        val back = close.decision as Decision.BackToNormal
        assertThat(back.notify).isFalse()
        assertThat(back.log.kind).isEqualTo(NotificationKind.SUPPRESSED)
        assertThat(back.log.suppressedReason).isEqualTo(SuppressedReason.SETTING)
    }

    @Test
    fun backToNormalOnNotifies() {
        val first = decide(opened(incident()), AlertSettings())
        val back = decide(closed(incident()), AlertSettings(), first.state).decision as Decision.BackToNormal
        assertThat(back.notify).isTrue()
        assertThat(back.log.kind).isEqualTo(NotificationKind.BACK_TO_NORMAL)
    }

    @Test
    fun switchesApplyFromTheStoredValues() {
        val base = AlertSettings(frequency = AlertFrequency.MORE)
        val applied = AlertTogglePrefs.apply(base, likelyAttack = false, worthALook = AlertTogglePrefs.WORTH_DIGEST, backToNormal = false)
        assertThat(applied).isEqualTo(
            AlertSettings(
                frequency = AlertFrequency.MORE,
                likelyAttackNotify = false,
                worthALookDigest = true,
                backToNormalNotify = false,
            ),
        )
        val unknown = AlertTogglePrefs.apply(base, likelyAttack = true, worthALook = "other", backToNormal = true)
        assertThat(unknown.worthALookDigest).isFalse()
    }
}
