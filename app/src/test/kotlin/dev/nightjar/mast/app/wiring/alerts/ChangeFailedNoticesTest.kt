package dev.nightjar.mast.app.wiring.alerts

import android.app.Application
import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.system.NoticeIds
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.PostResult
import dev.nightjar.mast.alerts.system.SystemNotices
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.ChangeNotice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.nightjar.mast.alerts.R as AlertsR

/** The notice "<change> failed": from the runtime flow to one system notice per feature and SIM. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChangeFailedNoticesTest {

    private val context: Application = ApplicationProvider.getApplicationContext()

    private class RecordingSink(var open: Boolean = true) : NoticeSink {
        val posted = mutableListOf<Triple<String, Int, Notification>>()

        override fun notify(tag: String, id: Int, notification: Notification) {
            posted += Triple(tag, id, notification)
        }

        override fun cancel(tag: String, id: Int) = Unit

        override fun canPost(channelId: String): Boolean = open
    }

    private fun notice(txn: Long) = ChangeNotice(
        txn = TxnId(txn),
        featureId = "block_2g",
        sim = SimSlot(0),
        reason = "readback_mismatch",
        expected = "lte_only",
        actual = "gsm_wcdma_lte",
    )

    @Test
    fun eachFailedChangeOfTheRuntimeIsPosted() = runTest {
        val flow = MutableSharedFlow<ChangeNotice>(extraBufferCapacity = 8)
        val posted = mutableListOf<ChangeNotice>()
        ChangeFailedNotices(flow) { posted += it }.start(backgroundScope)
        runCurrent()

        flow.emit(notice(1))
        flow.emit(notice(2))
        runCurrent()

        assertEquals(listOf(TxnId(1), TxnId(2)), posted.map { it.txn })
    }

    @Test
    fun eachChangeWithoutASavedOldValueGivesOneQuietNotice() = runTest {
        val events = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val sink = RecordingSink()
        val notifier = UnsavedPriorNotifier(context, sink, AlertsR.drawable.nj_alert_small_icon)
        UnsavedPriorNotices(events) { notifier.post(it) }.start(backgroundScope)
        runCurrent()

        events.emit("airplane_mode")
        runCurrent()

        assertEquals(1, sink.posted.size)
        assertEquals(UnsavedPriorNotifier.TAG, sink.posted.single().first)
        assertEquals(context.getString(dev.nightjar.mast.R.string.change_unsaved_title), sink.posted.single().third.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun aPostThatThrowsIsCountedAndTheNextNoticeStillShows() = runTest {
        val flow = MutableSharedFlow<ChangeNotice>(extraBufferCapacity = 8)
        val posted = mutableListOf<ChangeNotice>()
        val notices = ChangeFailedNotices(flow) {
            if (it.txn == TxnId(1)) throw SecurityException("synthetic post failure")
            posted += it
        }
        notices.start(backgroundScope)
        runCurrent()

        flow.emit(notice(1))
        flow.emit(notice(2))
        runCurrent()

        assertEquals(listOf(TxnId(2)), posted.map { it.txn })
        assertEquals(1L, notices.failedPosts)
    }

    @Test
    fun theNoticesStartOnce() = runTest {
        val notices = ChangeFailedNotices(MutableSharedFlow()) {}
        notices.start(backgroundScope)
        assertNull(notices.start(backgroundScope))
    }

    private fun systemNotices(sink: RecordingSink) =
        SystemNotices(context, sink, { 1_700_000_000_000L }, AlertsR.drawable.nj_alert_small_icon)

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun aFailedChangeIsReportedOnTheSilentChannelWithTheSimAndOneOpenProtectButton() {
        val sink = RecordingSink()

        assertEquals(PostResult.POSTED, systemNotices(sink).post(ChangeFailedNotices.noticeOf(notice(7))))

        val (tag, _, notification) = sink.posted.single()
        assertEquals(NoticeIds.TAG, tag)
        assertEquals(AlertChannelId.PROTECTION, notification.channelId)
        assertEquals("Block 2G failed on SIM 1", notification.title())
        assertEquals("2G still on.", notification.text())
        // One button, "Open Protect". No retry, no undo.
        assertEquals(listOf("Open Protect"), notification.actions.map { it.title.toString() })
        assertTrue(notification.contentIntent != null)
    }

    @Test
    fun aFeatureWithoutFixedWordsIsNamedByItsTitle() {
        val sink = RecordingSink()

        systemNotices(sink).post(ChangeFailedNotices.noticeOf(notice(8).copy(featureId = "block_3g", sim = SimSlot(1))))

        val notification = sink.posted.single().third
        // The feature title comes from the merged app resources ("Block 3G").
        assertEquals("Block 3G failed on SIM 2", notification.title())
        assertEquals("Setting not as chosen.", notification.text())
    }

    @Test
    fun aFeatureIdThatIsNotPlainStillGivesTheGeneralNotice() {
        val sink = RecordingSink()

        val notice = ChangeFailedNotices.noticeOf(notice(8).copy(featureId = "Not A Feature"))
        systemNotices(sink).post(notice)

        assertEquals(ChangeFailedNotices.UNKNOWN_FEATURE, notice.featureId)
        assertEquals("Change failed on SIM 1", sink.posted.single().third.title())
    }

    @Test
    fun aBlockedChannelPostsNothing() {
        val sink = RecordingSink(open = false)

        val result = systemNotices(sink).post(ChangeFailedNotices.noticeOf(notice(9)))

        assertEquals(PostResult.BLOCKED, result)
        assertTrue(sink.posted.isEmpty())
    }

    @Test
    fun theSameFeatureAndSimKeepOneNoticeAndADeviceChangeHasItsOwn() {
        val sink = RecordingSink()
        val notices = systemNotices(sink)

        notices.post(ChangeFailedNotices.noticeOf(notice(1)))
        notices.post(ChangeFailedNotices.noticeOf(notice(2)))
        notices.post(ChangeFailedNotices.noticeOf(notice(3).copy(sim = SimSlot.DEVICE)))

        val ids = sink.posted.map { it.second }
        assertEquals(ids[0], ids[1])
        assertTrue(ids[2] != ids[0])
        assertEquals("Block 2G failed", sink.posted.last().third.title())
    }
}
