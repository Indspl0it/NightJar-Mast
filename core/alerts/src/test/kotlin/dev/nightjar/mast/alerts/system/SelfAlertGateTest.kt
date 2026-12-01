package dev.nightjar.mast.alerts.system

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SelfAlertGateTest {
    private class Sink : NoticeSink {
        var posts = 0
        override fun notify(tag: String, id: Int, notification: Notification) {
            posts++
        }

        override fun cancel(tag: String, id: Int) = Unit
        override fun canPost(channelId: String): Boolean = true
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = Sink()
    private val off = HashSet<SelfAlertKind>()
    private val notices = SystemNotices(
        context, sink, { 1L }, android.R.drawable.ic_dialog_info,
        gate = SelfAlertGate { kind -> kind !in off },
    )
    private val changeFailed = SystemNotice.ChangeFailed("block_2g", setOf(SimSlot(0)))
    private val health = SystemNotice.HealthDegraded("hook_failed")

    @Test
    fun bothKindsPostWhileBothSwitchesAreOn() {
        assertThat(notices.post(changeFailed)).isEqualTo(PostResult.POSTED)
        assertThat(notices.post(health)).isEqualTo(PostResult.POSTED)
        assertThat(sink.posts).isEqualTo(2)
    }

    @Test
    fun aSwitchedOffKindIsNotPostedAndTheOtherStillIs() {
        off += SelfAlertKind.PROTECTION_CHANGES
        assertThat(notices.post(changeFailed)).isEqualTo(PostResult.BLOCKED)
        assertThat(notices.post(health)).isEqualTo(PostResult.POSTED)
        off.clear()
        off += SelfAlertKind.MONITORING_PROBLEMS
        assertThat(notices.post(health)).isEqualTo(PostResult.BLOCKED)
        assertThat(sink.posts).isEqualTo(1)
    }

    @Test
    fun noticesWithoutASwitchAlwaysPost() {
        off += SelfAlertKind.entries
        assertThat(notices.post(SystemNotice.MonitoringService)).isEqualTo(PostResult.POSTED)
    }
}
