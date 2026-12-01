package dev.nightjar.mast.alerts.decide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.decide.TestIncidents.MINUTE
import dev.nightjar.mast.alerts.decide.TestIncidents.SIGNAL
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.alerts.decide.TestIncidents.closed
import dev.nightjar.mast.alerts.decide.TestIncidents.finding
import dev.nightjar.mast.alerts.decide.TestIncidents.folded
import dev.nightjar.mast.alerts.decide.TestIncidents.incident
import dev.nightjar.mast.alerts.decide.TestIncidents.opened
import dev.nightjar.mast.alerts.decide.TestIncidents.raised
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Assert.assertThrows
import org.junit.Test

class AlertDeciderTest {

    private fun decide(
        update: IncidentUpdate,
        frequency: AlertFrequency = AlertFrequency.BALANCED,
        state: RateState = RateState.EMPTY,
        mutes: MuteSet = MuteSet.NONE,
        nowMs: Long = T0,
    ): DecisionResult =
        AlertDecider.decide(update, AlertSettings(frequency = frequency), state, mutes, nowMs)

    private inline fun <reified T : Decision> DecisionResult.decisionAs(): T {
        assertThat(decision).isInstanceOf(T::class.java)
        return decision as T
    }

    /** The state after a heads-up for [sims] at [atMs]. */
    private fun stateWithHeadsUp(atMs: Long, sims: List<SimSlot>): RateState =
        RateState.EMPTY.withHeadsUp(sims.toSet(), atMs)

    // ----- Table row: threat opened -----

    @Test
    fun likelyAttackOpenedGivesHeadsUpAtEveryFrequency() {
        AlertFrequency.entries.forEach { frequency ->
            val result = decide(opened(incident()), frequency)
            val post = result.decisionAs<Decision.Post>()
            assertThat(post.kind).isEqualTo(NotificationKind.HEADS_UP)
            assertThat(post.channel).isEqualTo(AlertChannelId.LIKELY)
            assertThat(post.reason).isNull()
            assertThat(post.supersedesHeld).isFalse()
            val expected = AlertLogEntry(
                kind = NotificationKind.HEADS_UP,
                channel = AlertChannelId.LIKELY,
                verdict = Verdict.LIKELY_ATTACK,
                sims = setOf(SIM_1),
                suppressedReason = null,
            )
            assertThat(post.log).isEqualTo(expected)
            assertThat(result.state.lastHeadsUpMs).containsExactly(SIM_1, T0)
            assertThat(result.state.incidents[IncidentId(1)]?.delivery).isEqualTo(Delivery.POSTED)
        }
    }

    @Test
    fun likelyAttackInsideTheWindowIsSilentWithRateLimitPerFrequency() {
        // Minutes after the first heads-up, and whether the second one is still rate limited.
        val cases = listOf(
            Triple(AlertFrequency.FEWER, 20L, true),
            Triple(AlertFrequency.FEWER, 45L, true),
            Triple(AlertFrequency.FEWER, 59L, true),
            Triple(AlertFrequency.FEWER, 60L, false),
            Triple(AlertFrequency.BALANCED, 20L, true),
            Triple(AlertFrequency.BALANCED, 29L, true),
            Triple(AlertFrequency.BALANCED, 30L, false),
            Triple(AlertFrequency.BALANCED, 45L, false),
            Triple(AlertFrequency.MORE, 20L, true),
            Triple(AlertFrequency.MORE, 30L, false),
        )
        cases.forEach { (frequency, minutes, limited) ->
            val first = decide(opened(incident(id = 1)), frequency, nowMs = T0)
            val second = decide(opened(incident(id = 2)), frequency, first.state, nowMs = T0 + minutes * MINUTE)
            val post = second.decisionAs<Decision.Post>()
            if (limited) {
                assertThat(post.kind).isEqualTo(NotificationKind.SILENT)
                assertThat(post.channel).isEqualTo(AlertChannelId.WORTH)
                assertThat(post.reason).isEqualTo(SuppressedReason.RATE_LIMIT)
                assertThat(post.log.suppressedReason).isEqualTo(SuppressedReason.RATE_LIMIT)
                // A silent post does not start a new window.
                assertThat(second.state.lastHeadsUpMs[SIM_1]).isEqualTo(T0)
            } else {
                assertThat(post.kind).isEqualTo(NotificationKind.HEADS_UP)
                assertThat(second.state.lastHeadsUpMs[SIM_1]).isEqualTo(T0 + minutes * MINUTE)
            }
        }
    }

    @Test
    fun secondLikelyAttackOnTheOtherSimIsAlsoHeadsUp() {
        val first = decide(opened(incident(id = 1, sims = setOf(SIM_1))))
        val second = decide(opened(incident(id = 2, sims = setOf(SIM_2))), state = first.state, nowMs = T0 + 5 * MINUTE)
        assertThat(first.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(second.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun incidentOnBothSimsIsHeadsUpWhenOneSimIsOutsideItsWindow() {
        val state = stateWithHeadsUp(T0, listOf(SIM_1))
        val both = setOf(SIM_1, SIM_2)
        val result = decide(opened(incident(id = 2, sims = both)), state = state, nowMs = T0 + 5 * MINUTE)
        assertThat(result.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(result.state.lastHeadsUpMs).containsExactly(SIM_1, T0 + 5 * MINUTE, SIM_2, T0 + 5 * MINUTE)
    }

    @Test
    fun incidentOnBothSimsIsSilentWhenBothSimsAreInsideTheWindow() {
        val state = stateWithHeadsUp(T0, listOf(SIM_1, SIM_2))
        val result = decide(opened(incident(id = 2, sims = setOf(SIM_1, SIM_2))), state = state, nowMs = T0 + MINUTE)
        val post = result.decisionAs<Decision.Post>()
        assertThat(post.kind).isEqualTo(NotificationKind.SILENT)
        assertThat(post.reason).isEqualTo(SuppressedReason.RATE_LIMIT)
    }

    @Test
    fun deviceWideIncidentUsesTheDeviceWindow() {
        val state = stateWithHeadsUp(T0, listOf(SIM_1))
        val device = setOf(SimSlot.DEVICE)
        val result = decide(opened(incident(id = 2, sims = device)), state = state, nowMs = T0 + MINUTE)
        assertThat(result.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(result.state.lastHeadsUpMs.keys).containsExactly(SIM_1, SimSlot.DEVICE)
    }

    @Test
    fun raiseToLikelyAttackIsNeverRateLimited() {
        AlertFrequency.entries.forEach { frequency ->
            val other = decide(opened(incident(id = 9)), frequency, nowMs = T0)
            val worth = incident(id = 1, verdict = Verdict.WORTH_A_LOOK)
            val first = decide(opened(worth), frequency, other.state, nowMs = T0 + MINUTE)
            val raise = decide(
                raised(worth.copy(verdict = Verdict.LIKELY_ATTACK), from = Verdict.WORTH_A_LOOK),
                frequency,
                first.state,
                nowMs = T0 + 2 * MINUTE,
            )
            val post = raise.decisionAs<Decision.Post>()
            assertThat(post.kind).isEqualTo(NotificationKind.HEADS_UP)
            // Fewer held the suspicious item. The heads-up replaces it.
            assertThat(post.supersedesHeld).isEqualTo(frequency == AlertFrequency.FEWER)
        }
    }

    @Test
    fun raiseFromInfoToLikelyAttackWithNoRecordIsHeadsUp() {
        val state = stateWithHeadsUp(T0, listOf(SIM_1))
        val update = raised(incident(verdict = Verdict.LIKELY_ATTACK), from = Verdict.INFO)
        val result = decide(update, state = state, nowMs = T0 + MINUTE)
        assertThat(result.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    // ----- Table row: suspicious opened, or info raised to suspicious -----

    @Test
    fun worthALookOpenedOrRaisedFollowsTheFrequency() {
        val worth = incident(verdict = Verdict.WORTH_A_LOOK)
        val updates = listOf(opened(worth), raised(worth, from = Verdict.INFO))
        updates.forEach { update ->
            AlertFrequency.entries.forEach { frequency ->
                val result = decide(update, frequency)
                if (frequency == AlertFrequency.FEWER) {
                    val hold = result.decisionAs<Decision.Hold>()
                    assertThat(hold.until).isEqualTo(HoldUntil.DIGEST)
                    assertThat(hold.closed).isFalse()
                    assertThat(hold.log.kind).isEqualTo(NotificationKind.SUPPRESSED)
                    assertThat(hold.log.suppressedReason).isEqualTo(SuppressedReason.FREQUENCY)
                    assertThat(result.state.incidents[worth.id]?.delivery).isEqualTo(Delivery.HELD_DIGEST)
                } else {
                    val post = result.decisionAs<Decision.Post>()
                    assertThat(post.kind).isEqualTo(NotificationKind.SILENT)
                    assertThat(post.channel).isEqualTo(AlertChannelId.WORTH)
                    assertThat(post.reason).isNull()
                    assertThat(post.log.suppressedReason).isNull()
                }
                // A suspicious item never starts a heads-up window.
                assertThat(result.state.lastHeadsUpMs).isEmpty()
            }
        }
    }

    // ----- Table row: fold count increased -----

    @Test
    fun foldOfPostedIncidentUpdatesOnlyOnMore() {
        listOf(AlertFrequency.BALANCED, AlertFrequency.MORE).forEach { frequency ->
            val first = decide(opened(incident()), frequency)
            val fold = decide(folded(incident(foldCount = 3)), frequency, first.state, nowMs = T0 + 29 * MINUTE)
            if (frequency == AlertFrequency.MORE) {
                val update = fold.decisionAs<Decision.Update>()
                assertThat(update.foldCount).isEqualTo(3)
                assertThat(update.channel).isEqualTo(AlertChannelId.LIKELY)
                assertThat(update.firstEpochMs).isEqualTo(T0)
                assertThat(update.lastEpochMs).isEqualTo(T0 + 29 * MINUTE)
                assertThat(update.log.kind).isEqualTo(NotificationKind.UPDATE)
            } else {
                val none = fold.decisionAs<Decision.NoAlert>()
                assertThat(none.log?.suppressedReason).isEqualTo(SuppressedReason.FREQUENCY)
            }
            assertThat(fold.state.incidents[IncidentId(1)]?.foldCount).isEqualTo(3)
        }
    }

    @Test
    fun foldOfHeldIncidentOnFewerPostsNothingAndWritesNoRow() {
        val worth = incident(verdict = Verdict.WORTH_A_LOOK)
        val first = decide(opened(worth), AlertFrequency.FEWER)
        val fold = decide(folded(worth.copy(foldCount = 2)), AlertFrequency.FEWER, first.state)
        assertThat(fold.decisionAs<Decision.NoAlert>().log).isNull()
        assertThat(fold.state.incidents[worth.id]?.foldCount).isEqualTo(2)
        assertThat(fold.state.incidents[worth.id]?.delivery).isEqualTo(Delivery.HELD_DIGEST)
    }

    @Test
    fun repeatedFoldCountIsNotAnUpdate() {
        val first = decide(opened(incident()), AlertFrequency.MORE)
        val fold = decide(folded(incident(foldCount = 2)), AlertFrequency.MORE, first.state)
        val again = decide(folded(incident(foldCount = 2)), AlertFrequency.MORE, fold.state)
        assertThat(fold.decision).isInstanceOf(Decision.Update::class.java)
        assertThat(again.decisionAs<Decision.NoAlert>().log).isNull()
    }

    // ----- Table row: info opened or folded -----

    @Test
    fun infoOpenedOrFoldedGivesNothingAtEveryFrequency() {
        val info = incident(verdict = Verdict.INFO)
        AlertFrequency.entries.forEach { frequency ->
            val open = decide(opened(info), frequency)
            assertThat(open.decisionAs<Decision.NoAlert>().log).isNull()
            assertThat(open.state.incidents).isEmpty()
            val fold = decide(folded(info.copy(foldCount = 4)), frequency, open.state)
            assertThat(fold.decisionAs<Decision.NoAlert>().log).isNull()
        }
    }

    // ----- Table row: incident closed -----

    @Test
    fun closeAfterANotificationGivesBackToNormalAtEveryFrequency() {
        AlertFrequency.entries.forEach { frequency ->
            listOf(Verdict.LIKELY_ATTACK, Verdict.WORTH_A_LOOK).forEach { verdict ->
                val inc = incident(verdict = verdict)
                val first = decide(opened(inc), frequency)
                val close = decide(closed(inc), frequency, first.state, nowMs = T0 + 40 * MINUTE)
                if (frequency == AlertFrequency.FEWER && verdict == Verdict.WORTH_A_LOOK) {
                    // Only in the digest: the next digest lists it.
                    val hold = close.decisionAs<Decision.Hold>()
                    assertThat(hold.until).isEqualTo(HoldUntil.DIGEST)
                    assertThat(hold.closed).isTrue()
                    assertThat(hold.log.suppressedReason).isEqualTo(SuppressedReason.FREQUENCY)
                } else {
                    val back = close.decisionAs<Decision.BackToNormal>()
                    assertThat(back.timeoutMs).isEqualTo(4L * 60 * MINUTE)
                    assertThat(back.log.kind).isEqualTo(NotificationKind.BACK_TO_NORMAL)
                    assertThat(back.log.channel).isEqualTo(AlertChannelId.NORMAL)
                }
                assertThat(close.state.incidents).isEmpty()
            }
        }
    }

    @Test
    fun closeOfInfoOrUnknownIncidentGivesNothing() {
        val info = incident(verdict = Verdict.INFO)
        val open = decide(opened(info))
        val close = decide(closed(info), state = open.state)
        assertThat(close.decisionAs<Decision.NoAlert>().log).isNull()
        val unknown = decide(closed(incident(id = 77)))
        assertThat(unknown.decisionAs<Decision.NoAlert>().log).isNull()
    }

    @Test
    fun repeatedCloseGivesNothing() {
        val first = decide(opened(incident()))
        val close = decide(closed(incident()), state = first.state)
        val again = decide(closed(incident()), state = close.state)
        assertThat(close.decision).isInstanceOf(Decision.BackToNormal::class.java)
        assertThat(again.decisionAs<Decision.NoAlert>().log).isNull()
    }

    // ----- Override 1: muted -----

    @Test
    fun mutedSignalGivesNothingWithMutedReasonAtEveryFrequency() {
        val mutes = MuteSet(listOf(Mute(SIGNAL, sim = null, mutedMs = T0 - MINUTE, untilMs = null)))
        AlertFrequency.entries.forEach { frequency ->
            listOf(Verdict.LIKELY_ATTACK, Verdict.WORTH_A_LOOK).forEach { verdict ->
                val result = decide(opened(incident(verdict = verdict)), frequency, mutes = mutes)
                val none = result.decisionAs<Decision.NoAlert>()
                assertThat(none.log?.suppressedReason).isEqualTo(SuppressedReason.MUTED)
                assertThat(result.state.lastHeadsUpMs).isEmpty()
            }
        }
    }

    @Test
    fun mutedIncidentTypeGivesNothing() {
        val mutes = MuteSet(listOf(Mute(IncidentType.FORCED_2G.key, sim = SIM_1, mutedMs = T0, untilMs = null)))
        val result = decide(opened(incident()), mutes = mutes)
        assertThat(result.decisionAs<Decision.NoAlert>().log?.suppressedReason).isEqualTo(SuppressedReason.MUTED)
    }

    @Test
    fun muteOnOneSimDoesNotMuteATwoSimIncident() {
        val mutes = MuteSet(listOf(Mute(SIGNAL, sim = SIM_1, mutedMs = T0 - MINUTE, untilMs = null)))
        val result = decide(opened(incident(sims = setOf(SIM_1, SIM_2))), mutes = mutes)
        assertThat(result.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun endedOrFutureMuteDoesNotMute() {
        val ended = Mute(SIGNAL, sim = null, mutedMs = T0 - 60 * MINUTE, untilMs = T0)
        val future = Mute(SIGNAL, sim = null, mutedMs = T0 + MINUTE, untilMs = null)
        val result = decide(opened(incident()), mutes = MuteSet(listOf(ended, future)))
        assertThat(result.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun muteDoesNotBlockBackToNormalOfAPostedNotification() {
        val first = decide(opened(incident()))
        val mutes = MuteSet(listOf(Mute(SIGNAL, sim = null, mutedMs = T0, untilMs = null)))
        val close = decide(closed(incident()), state = first.state, mutes = mutes, nowMs = T0 + MINUTE)
        assertThat(close.decision).isInstanceOf(Decision.BackToNormal::class.java)
    }

    @Test
    fun mutedFoldOfPostedIncidentGivesNoUpdate() {
        val first = decide(opened(incident()), AlertFrequency.MORE)
        val mutes = MuteSet(listOf(Mute(SIGNAL, sim = null, mutedMs = T0, untilMs = null)))
        val fold = decide(folded(incident(foldCount = 2)), AlertFrequency.MORE, first.state, mutes)
        assertThat(fold.decisionAs<Decision.NoAlert>().log?.suppressedReason).isEqualTo(SuppressedReason.MUTED)
    }

    // ----- Repeats, order and clock -----

    @Test
    fun repeatedOpenedEventGivesNothing() {
        val first = decide(opened(incident()))
        val again = decide(opened(incident()), state = first.state, nowMs = T0 + 40 * MINUTE)
        assertThat(again.decisionAs<Decision.NoAlert>().log).isNull()
        assertThat(again.state.lastHeadsUpMs).containsExactly(SIM_1, T0)
    }

    @Test
    fun lowerVerdictGivesNothing() {
        val first = decide(opened(incident()))
        val lower = IncidentUpdate(
            incident(verdict = Verdict.WORTH_A_LOOK),
            IncidentChange.UPDATED,
            Verdict.LIKELY_ATTACK,
        )
        assertThat(decide(lower, state = first.state).decisionAs<Decision.NoAlert>().log).isNull()
    }

    @Test
    fun updateForAnIncidentThatIsNotOpenGivesNothing() {
        val update = IncidentUpdate(incident(open = false), IncidentChange.UPDATED, Verdict.INFO)
        val result = decide(update)
        assertThat(result.decisionAs<Decision.NoAlert>().log).isNull()
        assertThat(result.state.incidents).isEmpty()
    }

    @Test
    fun clockThatMovesBackStillHonoursTheWindow() {
        val state = stateWithHeadsUp(T0 + 60 * MINUTE, listOf(SIM_1))
        val shortBack = decide(opened(incident(id = 2)), state = state, nowMs = T0 + 50 * MINUTE)
        assertThat(shortBack.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.SILENT)
        val longBack = decide(opened(incident(id = 3)), state = state, nowMs = T0 - 120 * MINUTE)
        assertThat(longBack.decisionAs<Decision.Post>().kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun oldWindowsArePrunedOnTheNextDecision() {
        val state = stateWithHeadsUp(T0, listOf(SIM_2))
        val result = decide(opened(incident(verdict = Verdict.INFO)), state = state, nowMs = T0 + 61 * MINUTE)
        assertThat(result.state.lastHeadsUpMs).isEmpty()
    }

    @Test
    fun timeBeforeTheEpochIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { decide(opened(incident()), nowMs = -1L) }
    }

    @Test
    fun everyEventGivesExactlyOneDecisionWithItsVerdictAndSims() {
        val both = setOf(SIM_1, SIM_2)
        val result = decide(opened(incident(sims = both)))
        val log = result.decision.log
        assertThat(log?.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(log?.sims).isEqualTo(both)
    }
}
