package dev.nightjar.mast.alerts.post

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.channel.AlertGroupKey
import dev.nightjar.mast.alerts.content.AlertAction
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.content.AlertLevel
import dev.nightjar.mast.alerts.content.SimChip
import dev.nightjar.mast.alerts.content.SimLabel
import dev.nightjar.mast.alerts.content.TextRef
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.HoldUntil
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.SuppressedReason
import dev.nightjar.mast.alerts.notify.AlertNotifier
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AlertPosterTest {

    private class Sink : PostSink {
        val posted = LinkedHashMap<Pair<String, Int>, Notification>()
        val blocked = HashSet<String>()
        var fail = false

        override fun notify(tag: String, id: Int, notification: Notification) {
            if (fail) throw SecurityException("no permission")
            posted[tag to id] = notification
        }

        override fun cancel(tag: String, id: Int) {
            posted.remove(tag to id)
        }

        override fun canPost(channelId: String): Boolean = channelId !in blocked

        override fun active(): List<ActiveAlert> = posted.map { (key, n) ->
            ActiveAlert(
                tag = key.first,
                id = key.second,
                group = n.group,
                summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                title = n.extras.getCharSequence(Notification.EXTRA_TITLE),
                text = n.extras.getCharSequence(Notification.EXTRA_TEXT),
            )
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = Sink()
    private val poster = AlertPoster(context, sink)

    private fun content(id: Long, verdict: Verdict, sim: SimLabel = SimLabel(TextRef("alert_sim_one", listOf("1")), SimChip.SIM_1)) =
        AlertContent(
            level = AlertLevel.TAP,
            incidentId = id,
            verdict = verdict,
            title = TextRef("alert_sim_id_asked_title"),
            sim = sim,
            tower = TextRef("alert_tower_new"),
            whenPhrase = TextRef("alert_when_just_now"),
            summary = TextRef("alert_sim_id_asked_summary"),
            harmless = listOf(TextRef("alert_sim_id_asked_harmless")),
            action = AlertAction("avoid_suspect_cell", TextRef("alert_action_avoid_suspect_cell")),
            evidence = emptyList(),
            gates = emptyList(),
            gateIds = emptyList(),
            honestLimit = TextRef("alert_sim_id_asked_limit"),
            technical = null,
            cell = TextRef("alert_cell", listOf("50117")),
            startEpochMs = START_MS,
            endEpochMs = START_MS + 5 * 60_000L,
        )

    private val savedZone: TimeZone = TimeZone.getDefault()

    @Before
    fun fixTheTimeZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After
    fun restoreTheTimeZone() = TimeZone.setDefault(savedZone)

    private fun headsUp(id: Long, sims: Set<SimSlot> = setOf(SimSlot(0))) = Decision.Post(
        incidentId = IncidentId(id),
        kind = NotificationKind.HEADS_UP,
        channel = AlertChannelId.LIKELY,
        verdict = Verdict.LIKELY_ATTACK,
        sims = sims,
        reason = null,
        supersedesHeld = false,
    )

    private fun silent(id: Long, verdict: Verdict = Verdict.WORTH_A_LOOK, sims: Set<SimSlot> = setOf(SimSlot(0))) =
        Decision.Post(
            incidentId = IncidentId(id),
            kind = NotificationKind.SILENT,
            channel = AlertChannelId.WORTH,
            verdict = verdict,
            sims = sims,
            reason = null,
            supersedesHeld = false,
        )

    private fun shown(id: Long): Notification? = sink.posted[AlertPoster.TAG to AlertNotifier.notificationId(IncidentId(id))]

    private fun summary(group: String): Notification? = sink.posted[AlertPoster.SUMMARY_TAG to AlertPoster.summaryId(group)]

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun aHeadsUpHasThePairedTitleAndTextTheBurstShapeAndOneLockdownButton() {
        val result = poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)

        assertThat(result).isEqualTo(PostResult.POSTED)
        val n = checkNotNull(shown(5))
        assertThat(n.channelId).isEqualTo(AlertChannelId.LIKELY)
        assertThat(n.title()).isEqualTo("Threat · Identity requests")
        assertThat(n.text()).isEqualTo("SIM 1 · Tower 50117 · 09:00")
        assertThat(n.smallIcon.resId).isEqualTo(R.drawable.ic_verdict_likely)
        assertThat(n.groupAlertBehavior).isEqualTo(Notification.GROUP_ALERT_CHILDREN)
        assertThat(n.actions).hasLength(1)
        assertThat(n.actions[0].title.toString()).isEqualTo("Lock down SIM 1")
        val button = shadowOf(n.actions[0].actionIntent).savedIntent.getStringExtra(RouteIntents.EXTRA_ROUTE)
        assertThat(RouteIntents.decodeRoute(button)).isEqualTo(Route.LockdownSheet(0))
        val tap = shadowOf(n.contentIntent).savedIntent.getStringExtra(RouteIntents.EXTRA_ROUTE)
        assertThat(RouteIntents.decodeRoute(tap)).isEqualTo(Route.Incident(5))
    }

    @Test
    fun theLockScreenShowsOnlyTheVerdictWord() {
        poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)
        poster.post(silent(6), content(6, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED)

        for ((id, word) in listOf(5L to "Threat", 6L to "Suspicious")) {
            val n = checkNotNull(shown(id))
            assertThat(n.visibility).isEqualTo(Notification.VISIBILITY_PRIVATE)
            val public = checkNotNull(n.publicVersion)
            assertThat(public.title()).isEqualTo("NightJar · $word")
            assertThat(public.text()).isNull()
            assertThat(public.actions).isNull()
        }
    }

    @Test
    fun aWorthALookIsSilentWithTheTriangleAndTheRecommendedAction() {
        poster.post(silent(6), content(6, Verdict.WORTH_A_LOOK), IncidentType.UNTRUSTED_TOWER)

        val n = checkNotNull(shown(6))
        assertThat(n.channelId).isEqualTo(AlertChannelId.WORTH)
        assertThat(n.smallIcon.resId).isEqualTo(R.drawable.ic_verdict_worth)
        assertThat(n.groupAlertBehavior).isEqualTo(Notification.GROUP_ALERT_SUMMARY)
        assertThat(n.actions).hasLength(1)
        assertThat(n.actions[0].title.toString()).isEqualTo("Mark untrusted")
        assertThat(n.title()).isEqualTo("Suspicious · Identity requests")
    }

    @Test
    fun aSimSettingIncidentGetsNoCellButtonInTheNotification() {
        val simSetting = content(6, Verdict.WORTH_A_LOOK).copy(reasons = listOf("suci_null_scheme"))

        poster.post(silent(6), simSetting, IncidentType.SIM_ID_REQUESTED)

        assertThat(checkNotNull(shown(6)).actions).isNull()
    }

    @Test
    fun theReasonsOfTheContentSurviveTheCutToTheGlanceLevel() {
        val simSetting = content(6, Verdict.WORTH_A_LOOK).copy(reasons = listOf("suci_null_scheme"))

        assertThat(simSetting.at(AlertLevel.GLANCE).reasons).containsExactly("suci_null_scheme")
    }

    @Test
    fun theTextLeavesOutTheCellAndTheTimeWhenTheyAreNotKnown() {
        val bare = content(6, Verdict.WORTH_A_LOOK).copy(cell = null, startEpochMs = null)

        poster.post(silent(6), bare, IncidentType.SIM_ID_REQUESTED)

        assertThat(checkNotNull(shown(6)).text()).isEqualTo("SIM 1")
    }

    @Test
    fun theBigTextAddsTheSummaryBelowTheLine() {
        poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)

        val big = checkNotNull(shown(5)).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertThat(big).isEqualTo(
            "SIM 1 · Tower 50117 · 09:00\n" + context.getString(R.string.alert_sim_id_asked_summary),
        )
    }

    @Test
    fun anInfoIncidentUsesTheWordNote() {
        poster.post(silent(8, verdict = Verdict.INFO), content(8, Verdict.INFO), IncidentType.NETWORK_DOWNGRADED)

        assertThat(checkNotNull(shown(8)).title()).startsWith("Info · ")
    }

    @Test
    fun aSilentPostAlertsOnlyThroughItsSummary() {
        poster.post(silent(6, verdict = Verdict.LIKELY_ATTACK), content(6, Verdict.LIKELY_ATTACK), IncidentType.FORCED_2G)

        val n = checkNotNull(shown(6))
        assertThat(n.groupAlertBehavior).isEqualTo(Notification.GROUP_ALERT_SUMMARY)
    }

    @Test
    fun backToNormalReplacesTheAlertWithTheSameIdAndGoesAwayAfterFourHours() {
        poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)
        val result = poster.post(
            Decision.BackToNormal(IncidentId(5), Verdict.LIKELY_ATTACK, setOf(SimSlot(0))),
            content(5, Verdict.LIKELY_ATTACK),
            IncidentType.SIM_ID_REQUESTED,
        )

        assertThat(result).isEqualTo(PostResult.POSTED)
        assertThat(sink.posted.keys.filter { it.first == AlertPoster.TAG }).hasSize(1)
        val n = checkNotNull(shown(5))
        assertThat(n.channelId).isEqualTo(AlertChannelId.NORMAL)
        assertThat(n.title()).isEqualTo("Back to normal · SIM 1")
        assertThat(n.text()).isEqualTo("Identity requests ended at 09:05.")
        assertThat(n.smallIcon.resId).isEqualTo(R.drawable.ic_verdict_normal)
        assertThat(n.timeoutAfter).isEqualTo(4L * 60 * 60 * 1000)
        assertThat(n.flags and Notification.FLAG_ONLY_ALERT_ONCE).isNotEqualTo(0)
        assertThat(n.actions).isNull()
        assertThat(checkNotNull(n.publicVersion).title()).isEqualTo("NightJar · Back to normal")
    }

    @Test
    fun anInfoIncidentGetsNoBackToNormal() {
        val result = poster.post(
            Decision.BackToNormal(IncidentId(9), Verdict.INFO, setOf(SimSlot(0))),
            content(9, Verdict.INFO),
            IncidentType.NETWORK_DOWNGRADED,
        )

        assertThat(result).isEqualTo(PostResult.SKIPPED_INFO)
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun aZeroTimeoutUsesTheFourHourDefault() {
        poster.post(
            Decision.BackToNormal(IncidentId(5), Verdict.WORTH_A_LOOK, setOf(SimSlot(0)), timeoutMs = 0L),
            content(5, Verdict.WORTH_A_LOOK),
            IncidentType.SIM_ID_REQUESTED,
        )

        assertThat(checkNotNull(shown(5)).timeoutAfter).isEqualTo(Decision.BACK_TO_NORMAL_TIMEOUT_MS)
    }

    @Test
    fun alertsOfOneSimShareAGroupAndTwoOfThemGetASummary() {
        val sim1 = AlertGroupKey.forSim(0)
        val sim2 = AlertGroupKey.forSim(1)
        val sim2Label = SimLabel(TextRef("alert_sim_one", listOf("2")), SimChip.SIM_2)

        poster.post(headsUp(1), content(1, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)
        assertThat(summary(sim1)).isNull()

        poster.post(silent(2), content(2, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED)
        poster.post(silent(3, sims = setOf(SimSlot(1))), content(3, Verdict.WORTH_A_LOOK, sim2Label), IncidentType.SIM_ID_REQUESTED)

        assertThat(checkNotNull(shown(1)).group).isEqualTo(sim1)
        assertThat(checkNotNull(shown(2)).group).isEqualTo(sim1)
        assertThat(checkNotNull(shown(3)).group).isEqualTo(sim2)
        val s = checkNotNull(summary(sim1))
        assertThat(s.group).isEqualTo(sim1)
        assertThat(s.flags and Notification.FLAG_GROUP_SUMMARY).isNotEqualTo(0)
        assertThat(s.groupAlertBehavior).isEqualTo(Notification.GROUP_ALERT_CHILDREN)
        assertThat(s.title()).isEqualTo("SIM 1")
        assertThat(s.text()).isEqualTo("2 alerts")
        assertThat(s.visibility).isEqualTo(Notification.VISIBILITY_PRIVATE)
        assertThat(summary(sim2)).isNull()

        poster.cancel(IncidentId(2))
        assertThat(summary(sim1)).isNull()
        assertThat(shown(1)).isNotNull()
    }

    @Test
    fun theSummaryListsAtMostFiveAlertsThenTheRest() {
        for (id in 1L..7L) poster.post(silent(id), content(id, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED)

        val s = checkNotNull(summary(AlertGroupKey.forSim(0)))
        assertThat(s.text()).isEqualTo("7 alerts")
        val lines = s.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        assertThat(lines).hasLength(AlertPoster.MAX_SUMMARY_LINES)
        assertThat(s.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT).toString()).isEqualTo("And 2 more")
    }

    @Test
    fun bothSimsAndTheDeviceUseTheDeviceGroup() {
        val both = SimLabel(TextRef("alert_sim_both"), SimChip.BOTH_SIMS)
        poster.post(headsUp(1, setOf(SimSlot(0), SimSlot(1))), content(1, Verdict.LIKELY_ATTACK, both), IncidentType.SIM_ID_REQUESTED)

        val n = checkNotNull(shown(1))
        assertThat(n.group).isEqualTo(AlertGroupKey.forSim(SimSlot.DEVICE.index))
        assertThat(n.text()).isEqualTo("Both SIMs · Tower 50117 · 09:00")
        assertThat(n.actions[0].title.toString()).isEqualTo("Lock down")
        val button = shadowOf(n.actions[0].actionIntent).savedIntent.getStringExtra(RouteIntents.EXTRA_ROUTE)
        assertThat(RouteIntents.decodeRoute(button)).isEqualTo(Route.LockdownSheet(null))
    }

    @Test
    fun anUpdateShowsTheFoldCountAndDoesNotAlertAgain() {
        val update = Decision.Update(
            incidentId = IncidentId(5),
            channel = AlertChannelId.WORTH,
            verdict = Verdict.WORTH_A_LOOK,
            sims = setOf(SimSlot(0)),
            foldCount = 3,
            firstEpochMs = 1_700_000_000_000L,
            lastEpochMs = 1_700_000_900_000L,
        )

        assertThat(poster.post(update, content(5, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED)).isEqualTo(PostResult.POSTED)

        val n = checkNotNull(shown(5))
        val sub = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString()
        assertThat(sub).isEqualTo("3 times, 22:13 to 22:28")
        assertThat(n.flags and Notification.FLAG_ONLY_ALERT_ONCE).isNotEqualTo(0)
        assertThat(n.`when`).isEqualTo(1_700_000_900_000L)
    }

    @Test
    fun anUpdateWithTimesOutOfOrderShowsTheEarlierTimeFirst() {
        val update = Decision.Update(
            incidentId = IncidentId(5),
            channel = AlertChannelId.WORTH,
            verdict = Verdict.WORTH_A_LOOK,
            sims = setOf(SimSlot(0)),
            foldCount = 2,
            firstEpochMs = 1_700_000_900_000L,
            lastEpochMs = 1_700_000_000_000L,
        )

        poster.post(update, content(5, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED)

        val n = checkNotNull(shown(5))
        assertThat(n.`when`).isEqualTo(1_700_000_900_000L)
    }

    @Test
    fun aBlockedChannelPostsNothing() {
        sink.blocked += AlertChannelId.LIKELY

        assertThat(poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED))
            .isEqualTo(PostResult.BLOCKED)
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun aBlockedBackToNormalRemovesTheOldAlert() {
        poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED)
        sink.blocked += AlertChannelId.NORMAL

        val result = poster.post(
            Decision.BackToNormal(IncidentId(5), Verdict.LIKELY_ATTACK, setOf(SimSlot(0))),
            content(5, Verdict.LIKELY_ATTACK),
            IncidentType.SIM_ID_REQUESTED,
        )

        assertThat(result).isEqualTo(PostResult.BLOCKED)
        assertThat(shown(5)).isNull()
    }

    @Test
    fun contentOfAnotherIncidentIsRefused() {
        assertThat(poster.post(headsUp(5), content(6, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED))
            .isEqualTo(PostResult.CONTENT_MISMATCH)
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun aSystemFailureIsReturnedAndNotThrown() {
        sink.fail = true

        assertThat(poster.post(headsUp(5), content(5, Verdict.LIKELY_ATTACK), IncidentType.SIM_ID_REQUESTED))
            .isEqualTo(PostResult.FAILED)
    }

    @Test
    fun decisionsThatHoldPostNothing() {
        val sims = setOf(SimSlot(0))
        val decisions = listOf(
            Decision.Hold(IncidentId(5), Verdict.WORTH_A_LOOK, sims, HoldUntil.DIGEST, closed = false),
            Decision.NoAlert(IncidentId(5), null),
        )
        for (decision in decisions) {
            assertThat(poster.post(decision, content(5, Verdict.WORTH_A_LOOK), IncidentType.SIM_ID_REQUESTED))
                .isEqualTo(PostResult.NOTHING_TO_POST)
        }
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun anUnknownTextKeyLeavesThatPartOut() {
        val c = content(5, Verdict.LIKELY_ATTACK).copy(
            title = TextRef("alert_no_such_key"),
            cell = TextRef("alert_no_such_cell"),
        )

        poster.post(headsUp(5), c, IncidentType.SIM_ID_REQUESTED)

        val n = checkNotNull(shown(5))
        assertThat(n.title()).isEqualTo("Threat")
        assertThat(n.text()).isEqualTo("SIM 1 · 09:00")
    }

    @Test
    fun eachVerdictHasItsOwnShape() {
        assertThat(VerdictShape.of(Verdict.LIKELY_ATTACK)).isEqualTo(VerdictShape.BURST)
        assertThat(VerdictShape.of(Verdict.WORTH_A_LOOK)).isEqualTo(VerdictShape.TRIANGLE)
        assertThat(VerdictShape.of(null)).isEqualTo(VerdictShape.CIRCLE)
        assertThat(VerdictShape.entries.map { it.drawable }.toSet()).hasSize(VerdictShape.entries.size)
    }

    private companion object {
        /** 2026-11-22 09:00 UTC. */
        const val START_MS: Long = 1_795_338_000_000L
    }
}
