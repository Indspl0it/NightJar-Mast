package dev.nightjar.mast.app.wiring.module

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.system.NoticeSink
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import dev.nightjar.mast.alerts.R as AlertsR

@RunWith(RobolectricTestRunner::class)
class ModuleRebootNotifierTest {

    private class FakeSink(var allowed: Boolean = true) : NoticeSink {
        val posted = mutableMapOf<Pair<String, Int>, Notification>()

        override fun notify(tag: String, id: Int, notification: Notification) {
            posted[tag to id] = notification
        }

        override fun cancel(tag: String, id: Int) {
            posted.remove(tag to id)
        }

        override fun canPost(channelId: String): Boolean = allowed
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = FakeSink()
    private val notifier = ModuleRebootNotifier(context, sink, AlertsR.drawable.nj_alert_small_icon)

    @Test
    fun theOfferHasTheRestartButtonForTheAppReceiver() {
        assertThat(notifier.offer()).isTrue()

        val n = sink.posted.getValue(ModuleRebootNotifier.TAG to ModuleRebootNotifier.ID)
        assertThat(n.channelId).isEqualTo(AlertChannelId.HEALTH)
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo("NightJar installed the boot module")
        assertThat(n.actions).hasLength(1)
        assertThat(n.actions[0].title.toString()).isEqualTo("Restart now")
        val intent: Intent = shadowOf(n.actions[0].actionIntent).savedIntent
        assertThat(intent.action).isEqualTo(ModuleRebootReceiver.ACTION_RESTART)
        assertThat(intent.component?.className).isEqualTo(ModuleRebootReceiver::class.java.name)
    }

    @Test
    fun aSecondOfferReplacesTheFirstAndABlockedChannelPostsNothing() {
        notifier.offer()
        notifier.offer()
        assertThat(sink.posted).hasSize(1)

        val blocked = FakeSink(allowed = false)
        assertThat(ModuleRebootNotifier(context, blocked, AlertsR.drawable.nj_alert_small_icon).offer()).isFalse()
        assertThat(blocked.posted).isEmpty()
    }

    @Test
    fun eachFailureHasItsReasonText() {
        fun text(kind: ModuleInstallFailure, detail: String? = null) = ModuleInstallWiringModule.describe(context, kind, detail)

        assertThat(text(ModuleInstallFailure.PACKAGE)).contains("missing or damaged")
        assertThat(text(ModuleInstallFailure.ROOT)).contains("root access")
        assertThat(text(ModuleInstallFailure.NO_MANAGER)).contains("Magisk, KernelSU or APatch")
        assertThat(text(ModuleInstallFailure.PROVIDER)).startsWith("The root manager did not install the module.")
        assertThat(text(ModuleInstallFailure.UNEXPECTED)).isEqualTo("The install did not complete. Try again.")
    }

    @Test
    fun aBridgeCodeNeverReachesTheUser() {
        fun text(detail: String?) = ModuleInstallWiringModule.describe(context, ModuleInstallFailure.PROVIDER, detail)
        val codes = listOf(
            "bad_sha256", "no_staged_zip", "staged_hash_mismatch", "module_not_installed", "invalid_staged_zip",
            "invalid_provider", "no_txn", "no_writer_key", "did_not_run", "command_failed", "timeout",
        )
        for (code in codes) {
            assertThat(text(code)).doesNotContain(code)
            assertThat(text(code)).doesNotContain("_")
        }
        assertThat(text("did_not_run")).startsWith("The root bridge did not start the install.")
        assertThat(text("timeout")).contains("too long")
        // An unknown code and the free text of the root manager give the general sentence only.
        assertThat(text("brand_new_code")).isEqualTo(text(null))
        assertThat(text("! Unzip error")).isEqualTo(text(" "))
        assertThat(text("! Unzip error")).doesNotContain("Unzip")
    }
}
