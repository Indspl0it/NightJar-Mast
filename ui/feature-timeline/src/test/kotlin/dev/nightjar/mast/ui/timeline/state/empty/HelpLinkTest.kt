package dev.nightjar.mast.ui.timeline.state.empty

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.activity.ComponentActivity
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The in-package help link: its names, the resolve check and the start. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HelpLinkTest {

    private val app = RuntimeEnvironment.getApplication()

    @Test
    fun `the names match the help viewer contract`() {
        assertThat(HelpLink.ACTION_OPEN_HELP).isEqualTo("dev.nightjar.mast.action.OPEN_HELP")
        assertThat(HelpLink.EXTRA_PAGE).isEqualTo("page")
        assertThat(HelpLink.PAGE_SELF_TESTS).isEqualTo("self-tests")
    }

    @Test
    fun `the intent stays in this package and names the page`() {
        val intent = HelpLink.intent(app.packageName, HelpLink.PAGE_SELF_TESTS)
        assertThat(intent.action).isEqualTo(HelpLink.ACTION_OPEN_HELP)
        assertThat(intent.`package`).isEqualTo(app.packageName)
        assertThat(intent.getStringExtra(HelpLink.EXTRA_PAGE)).isEqualTo("self-tests")
    }

    @Test
    fun `nothing starts when no activity resolves the intent`() {
        assertThat(HelpLink.open(app, HelpLink.PAGE_SELF_TESTS)).isFalse()
        assertThat(shadowOf(app).nextStartedActivity).isNull()
    }

    @Test
    fun `a resolved help viewer starts from the application in a new task`() {
        registerViewer()
        assertThat(HelpLink.open(app, HelpLink.PAGE_SELF_TESTS)).isTrue()
        val started = shadowOf(app).nextStartedActivity
        assertThat(started.action).isEqualTo(HelpLink.ACTION_OPEN_HELP)
        assertThat(started.`package`).isEqualTo(app.packageName)
        assertThat(started.getStringExtra(HelpLink.EXTRA_PAGE)).isEqualTo("self-tests")
        assertThat(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
    }

    @Test
    fun `a resolved help viewer starts from an activity in the same task`() {
        registerViewer()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        assertThat(HelpLink.open(activity, HelpLink.PAGE_SELF_TESTS)).isTrue()
        val started = shadowOf(activity).nextStartedActivity
        assertThat(started.action).isEqualTo(HelpLink.ACTION_OPEN_HELP)
        assertThat(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isEqualTo(0)
    }

    private fun registerViewer() {
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = app.packageName
                name = "dev.nightjar.mast.help.HelpActivity"
            }
        }
        // The replacement registers a manifest activity; this test needs only a resolve result.
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager)
            .addResolveInfoForIntent(HelpLink.intent(app.packageName, HelpLink.PAGE_SELF_TESTS), info)
    }
}
