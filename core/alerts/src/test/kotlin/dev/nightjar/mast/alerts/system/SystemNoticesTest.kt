package dev.nightjar.mast.alerts.system

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Records posts and cancels. */
private class RecordingSink : NoticeSink {
    val posted = LinkedHashMap<Pair<String, Int>, Notification>()
    val cancelled = ArrayList<Pair<String, Int>>()
    var blocked = false
    var fail = false

    override fun notify(tag: String, id: Int, notification: Notification) {
        if (fail) throw SecurityException("no permission")
        posted[tag to id] = notification
    }

    override fun cancel(tag: String, id: Int) {
        if (fail) throw SecurityException("no permission")
        cancelled += tag to id
        posted.remove(tag to id)
    }

    override fun canPost(channelId: String): Boolean = !blocked
}

@RunWith(RobolectricTestRunner::class)
class SystemNoticesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_700_000_000_000L
    private val sink = RecordingSink()
    private val notices = SystemNotices(context, sink, { now }, android.R.drawable.ic_dialog_info)

    private val export = SystemNotice.ExportReady(7L, Uri.parse("content://dev.nightjar.mast.exports/7"), "application/zip")

    private val all: List<SystemNotice> = listOf(
        SystemNotice.LockdownActive(emptySet(), now + 60_000L),
        SystemNotice.MonitoringService,
        SystemNotice.HealthDegraded("hook_failed"),
        SystemNotice.ResearchActive(ResearchKind.CAPTURE),
        export,
        SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(0))),
    )

    private companion object {
        // The feature IDs of the enforcement catalog (core/enforcement assets, features folder).
        val CATALOG_FEATURES = listOf(
            "apply_now_restart", "avoid_suspect_cell", "block_2g", "block_3g", "carrier_app_inventory",
            "coarse_location", "disable_log_upload", "disable_mdt", "esim_change_confirm", "forwarding_revert",
            "ignore_legacy_redirect", "legacy_positioning_knobs", "lpp_gating", "network_hint_policy",
            "nv_knob_explorer", "pdc_mcfg_selection", "qcom_fake_bts_barring", "radio_kill_switch",
            "redirection_hardening", "reject_backoff", "require_encryption", "sa_n1_mode", "supl_xtra_control",
            "telemetry_firewall", "transparency_events", "volte_vowifi_kill",
        )
    }

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private val Notification.ongoing: Boolean get() = flags and Notification.FLAG_ONGOING_EVENT != 0
    private val Notification.countsDown: Boolean
        get() = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) &&
            extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)

    private fun routeOf(intent: PendingIntent): Route? =
        RouteIntents.decodeRoute(shadowOf(intent).savedIntent.getStringExtra(RouteIntents.EXTRA_ROUTE))

    @Test
    fun eachTypeUsesItsChannel() {
        val expected = listOf(
            AlertChannelId.PROTECTION,
            AlertChannelId.MONITORING,
            AlertChannelId.HEALTH,
            AlertChannelId.RESEARCH,
            AlertChannelId.EXPORTS,
        )
        val used = all.map { notices.build(it).channelId }
        assertThat(expected).containsNoDuplicates()
        // Several notice types may share a channel. Each one must use one of the five channels,
        // and the five channels together must all be in use.
        assertThat(used.toSet()).containsExactlyElementsIn(expected)
    }

    @Test
    fun everyNoticeIsLocalOnlyAndHasATap() {
        for (notice in all) {
            val n = notices.build(notice)
            assertThat(n.flags and Notification.FLAG_LOCAL_ONLY).isNotEqualTo(0)
            assertThat(n.contentIntent).isNotNull()
        }
    }

    @Test
    fun lockdownIsOngoingWithRestoreThatOpensTheSheet() {
        val n = notices.build(SystemNotice.LockdownActive(setOf(SimSlot(1)), now + 60_000L))
        assertThat(n.ongoing).isTrue()
        assertThat(n.title()).isEqualTo("Lockdown on")
        assertThat(n.text()).isEqualTo("Scope: 1 SIM.")
        assertThat(n.countsDown).isTrue()
        assertThat(n.`when`).isEqualTo(now + 60_000L)
        assertThat(routeOf(n.contentIntent)).isEqualTo(Route.Protect)
        assertThat(n.actions).hasLength(1)
        assertThat(n.actions[0].title.toString()).isEqualTo("Restore")
        assertThat(routeOf(n.actions[0].actionIntent)).isEqualTo(Route.LockdownSheet(1))
    }

    @Test
    fun lockdownForAllSimsWithoutEndShowsNoCountdown() {
        val n = notices.build(SystemNotice.LockdownActive(emptySet(), null))
        assertThat(n.text()).isEqualTo("Scope: all SIMs.")
        assertThat(n.countsDown).isFalse()
        assertThat(routeOf(n.actions[0].actionIntent)).isEqualTo(Route.LockdownSheet(null))
        val two = notices.build(SystemNotice.LockdownActive(setOf(SimSlot(0), SimSlot(1)), null))
        assertThat(two.text()).isEqualTo("Scope: 2 SIMs.")
        assertThat(routeOf(two.actions[0].actionIntent)).isEqualTo(Route.LockdownSheet(null))
    }

    @Test
    fun monitoringServiceNotification() {
        val n = notices.monitoringNotification()
        assertThat(n.channelId).isEqualTo(AlertChannelId.MONITORING)
        assertThat(n.text()).isEqualTo("Monitoring")
        assertThat(n.ongoing).isTrue()
        assertThat(notices.monitoringNotificationId).isNotEqualTo(0)
    }

    @Test
    fun theMonitoringNotificationShowsTheStateAndTheLevelWhenKnown() {
        assertThat(notices.monitoringNotification(MonitoringWord.LIVE, LevelWord.GUARD).text()).isEqualTo("Live · Prevent")
        assertThat(notices.monitoringNotification(MonitoringWord.LIMITED, null).text()).isEqualTo("Limited")
        assertThat(notices.monitoringNotification(null, LevelWord.LOCKDOWN).text()).isEqualTo("Lockdown")
        assertThat(notices.monitoringNotification(MonitoringWord.NOT_WATCHING, LevelWord.WATCH).text())
            .isEqualTo("Not monitored · Detect")
        assertThat(notices.monitoringNotification(MonitoringWord.STARTING, LevelWord.GUARD).text())
            .isEqualTo("Starting · Prevent")
        assertThat(notices.monitoringNotification(null, null).text()).isEqualTo("Monitoring")
        val n = notices.monitoringNotification(MonitoringWord.LIVE, LevelWord.GUARD)
        assertThat(n.ongoing).isTrue()
        assertThat(n.channelId).isEqualTo(AlertChannelId.MONITORING)
    }

    @Test
    fun aFailedChangeReportsTheFailureOnTheSimAndOpensProtect() {
        val n = notices.build(SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(0))))

        assertThat(n.channelId).isEqualTo(AlertChannelId.PROTECTION)
        assertThat(n.title()).isEqualTo("Block 2G failed on SIM 1")
        assertThat(n.text()).isEqualTo("2G still on.")
        assertThat(n.ongoing).isFalse()
        assertThat(n.`when`).isEqualTo(now)
        assertThat(routeOf(n.contentIntent)).isEqualTo(Route.Protect)
        // One button, "Open Protect". It offers no retry and no undo.
        assertThat(n.actions).hasLength(1)
        assertThat(n.actions[0].title.toString()).isEqualTo("Open Protect")
        assertThat(routeOf(n.actions[0].actionIntent)).isEqualTo(Route.Protect)
    }

    @Test
    fun aFailedChangeNamesBothSimsOrNoSim() {
        val both = notices.build(SystemNotice.ChangeFailed("avoid_suspect_cell", setOf(SimSlot(0), SimSlot(1))))
        val phone = notices.build(SystemNotice.ChangeFailed("require_encryption", emptySet()))
        // A feature without fixed words and without a title in these resources uses the general words.
        val device = notices.build(SystemNotice.ChangeFailed("block_3g", setOf(SimSlot.DEVICE)))

        assertThat(both.title()).isEqualTo("Mark untrusted failed on both SIMs")
        assertThat(both.text()).isEqualTo("Cell not avoided.")
        assertThat(phone.title()).isEqualTo("Require encryption failed")
        assertThat(device.title()).isEqualTo("Change failed")
        assertThat(device.text()).isEqualTo("Setting not as chosen.")
    }

    @Test
    fun eachFeatureMapsToItsFixedWordsOrToOther() {
        for (change in FailedChange.entries) {
            val id = change.featureId ?: continue
            assertThat(FailedChange.of(id)).isEqualTo(change)
        }
        assertThat(FailedChange.of("block_3g")).isEqualTo(FailedChange.OTHER)
        assertThat(FailedChange.of("lockdown")).isEqualTo(FailedChange.OTHER)
    }

    @Test
    fun theMonitoringWordsAreTheGlossaryTerms() {
        assertThat(MonitoringWord.of(MonitoringState.LIVE)).isEqualTo(MonitoringWord.LIVE)
        assertThat(MonitoringWord.of(MonitoringState.DEGRADED)).isEqualTo(MonitoringWord.LIMITED)
        assertThat(MonitoringWord.of(MonitoringState.BLIND)).isEqualTo(MonitoringWord.NOT_WATCHING)
        assertThat(MonitoringWord.of(MonitoringState.STARTING)).isEqualTo(MonitoringWord.STARTING)
        assertThat(Level.entries.map { LevelWord.of(it).name }).isEqualTo(Level.entries.map { it.name })
    }

    @Test
    fun everyFailedChangeHasATitleAndAReasonAndNoRetryText() {
        for (feature in FailedChange.entries.map { it.featureId ?: "block_3g" }) {
            val n = notices.build(SystemNotice.ChangeFailed(feature, setOf(SimSlot(1))))
            assertThat(n.title()).endsWith(" failed on SIM 2")
            assertThat(n.text()).isNotEmpty()
            assertThat(n.text()).doesNotContain("?")
            val words = (n.title() + " " + n.text() + " " + n.actions[0].title).lowercase()
            assertThat(words).doesNotContain("retry")
            assertThat(words).doesNotContain("try again")
            assertThat(words).doesNotContain("undo")
        }
    }

    @Test
    fun aFailedChangePostsOneNoticePerChangeAndSimAndReplacesTheSameOne() {
        notices.post(SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(0))))
        notices.post(SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(1))))
        notices.post(SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(0))))
        notices.post(SystemNotice.ChangeFailed("block_3g", setOf(SimSlot(0))))
        // Two features with no fixed words still get a notice each.
        notices.post(SystemNotice.ChangeFailed("disable_mdt", setOf(SimSlot(0))))

        assertThat(sink.posted).hasSize(4)
        val ids = sink.posted.keys.map { it.second }
        assertThat(ids.all { it in NoticeIds.LOWEST_ID..NoticeIds.HIGHEST_ID }).isTrue()
    }

    @Test
    fun aFailedChangeSlotIsTheOneSimOrTheWholePhone() {
        assertThat(NoticeKey.ChangeFailed.slotOf(setOf(SimSlot(3)))).isEqualTo(3)
        assertThat(NoticeKey.ChangeFailed.slotOf(setOf(SimSlot(0), SimSlot(1)))).isEqualTo(NoticeKey.ChangeFailed.ALL_SLOT)
        assertThat(NoticeKey.ChangeFailed.slotOf(emptySet())).isEqualTo(NoticeKey.ChangeFailed.ALL_SLOT)
        assertThat(NoticeKey.ChangeFailed.slotOf(setOf(SimSlot.DEVICE))).isEqualTo(NoticeKey.ChangeFailed.ALL_SLOT)
        assertThat(NoticeKey.ChangeFailed.slotOf(setOf(SimSlot(40)))).isEqualTo(NoticeKey.ChangeFailed.ALL_SLOT)
    }

    @Test
    fun healthAndResearchOpenTheirScreens() {
        assertThat(routeOf(notices.build(SystemNotice.HealthDegraded("hook_failed")).contentIntent)).isEqualTo(Route.Health)
        for (kind in ResearchKind.entries) {
            val n = notices.build(SystemNotice.ResearchActive(kind))
            assertThat(n.ongoing).isTrue()
            assertThat(routeOf(n.contentIntent)).isEqualTo(Route.Research)
        }
    }

    @Test
    fun aLostStoreKeyNamesTheStartFreshActionOnHealth() {
        val n = notices.build(SystemNotice.HealthDegraded(SystemNotice.HealthDegraded.REASON_STORE_KEY_LOST))
        assertThat(n.title()).isEqualTo("Stored data unreadable")
        assertThat(n.text()).isEqualTo("Store key lost on this phone. Start fresh in Monitoring.")
        assertThat(routeOf(n.contentIntent)).isEqualTo(Route.Health)
        val other = notices.build(SystemNotice.HealthDegraded("hook_failed"))
        assertThat(other.title()).isEqualTo("Monitoring problem")
    }

    @Test
    fun exportTapOpensTheShareSheetWithReadAccess() {
        val n = notices.build(export)
        val chooser = shadowOf(n.contentIntent).savedIntent
        assertThat(chooser.action).isEqualTo(Intent.ACTION_CHOOSER)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertThat(send.action).isEqualTo(Intent.ACTION_SEND)
        assertThat(send.type).isEqualTo("application/zip")
        assertThat(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION).isNotEqualTo(0)
        assertThat(n.flags and Notification.FLAG_AUTO_CANCEL).isNotEqualTo(0)
    }

    @Test
    fun postAndCancelUseTheTagAndTheIdOfTheKey() {
        for (notice in all) {
            assertThat(notices.post(notice)).isEqualTo(PostResult.POSTED)
        }
        assertThat(sink.posted.keys.map { it.first }.toSet()).containsExactly(NoticeIds.TAG)
        assertThat(notices.cancel(NoticeKey.Export(7L))).isTrue()
        assertThat(sink.cancelled).containsExactly(NoticeIds.TAG to NoticeIds.notificationId(NoticeKey.Export(7L)))
        assertThat(sink.posted).hasSize(all.size - 1)
    }

    @Test
    fun blockedAndFailedPosts() {
        sink.blocked = true
        assertThat(notices.post(SystemNotice.MonitoringService)).isEqualTo(PostResult.BLOCKED)
        sink.blocked = false
        sink.fail = true
        assertThat(notices.post(SystemNotice.MonitoringService)).isEqualTo(PostResult.FAILED)
        assertThat(notices.cancel(NoticeKey.Monitoring)).isFalse()
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun idsAreInTheSystemRangeAndNeverCollide() {
        val keys = listOf(
            NoticeKey.Lockdown,
            NoticeKey.Monitoring,
            NoticeKey.Health,
            NoticeKey.Research(ResearchKind.CAPTURE),
            NoticeKey.Research(ResearchKind.LOG_MASK),
            NoticeKey.Export(1L),
            NoticeKey.Export(999_999L),
            NoticeKey.Export(Long.MAX_VALUE),
        ) + CATALOG_FEATURES.flatMap { feature ->
            (0..NoticeKey.ChangeFailed.ALL_SLOT).map { NoticeKey.ChangeFailed(feature, it) }
        }
        val ids = keys.map { NoticeIds.notificationId(it) }
        assertThat(ids.toSet()).hasSize(keys.size)
        for (id in ids) {
            assertThat(id).isAtLeast(NoticeIds.LOWEST_ID)
            assertThat(id).isAtMost(NoticeIds.HIGHEST_ID)
            // Incident notifications use IDs from incident rows, which are never negative.
            assertThat(id).isLessThan(0)
        }
        val codes = keys.flatMap { k -> NoticeAction.entries.map { NoticeIds.requestCode(k, it) } }
        assertThat(codes.toSet()).hasSize(codes.size)
        // Incident request codes stay below 800 million.
        assertThat(codes.minOrNull()!!).isAtLeast(1_000_000_000)
        assertThat(codes.maxOrNull()!!).isAtMost(Int.MAX_VALUE)
    }

    @Test
    fun invalidNoticesAreRefusedAtConstruction() {
        assertThrows(IllegalArgumentException::class.java) { SystemNotice.LockdownActive(setOf(SimSlot.DEVICE), null) }
        assertThrows(IllegalArgumentException::class.java) { SystemNotice.HealthDegraded("a".repeat(65)) }
        assertThrows(IllegalArgumentException::class.java) { NoticeKey.ChangeFailed("block_2g", 9) }
        assertThrows(IllegalArgumentException::class.java) { NoticeKey.ChangeFailed("block_2g", -1) }
        assertThrows(IllegalArgumentException::class.java) { SystemNotice.ChangeFailed("", emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { SystemNotice.ChangeFailed("Block 2G", emptySet()) }
        assertThrows(IllegalArgumentException::class.java) {
            SystemNotice.ExportReady(0L, Uri.parse("content://x/1"), "application/zip")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SystemNotice.ExportReady(1L, Uri.parse("file:///sdcard/x.zip"), "application/zip")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SystemNotice.ExportReady(1L, Uri.parse("content://x/1"), "zip")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SystemNotices(context, sink, { now }, 0)
        }
    }

    @Test
    fun brokenClockNeverThrows() {
        val broken = SystemNotices(context, sink, { error("clock") }, android.R.drawable.ic_dialog_info)
        val n = broken.build(SystemNotice.LockdownActive(emptySet(), now))
        assertThat(n.countsDown).isFalse()
    }
}
