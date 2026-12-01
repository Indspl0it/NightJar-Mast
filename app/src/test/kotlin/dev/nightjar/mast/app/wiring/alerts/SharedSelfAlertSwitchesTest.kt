package dev.nightjar.mast.app.wiring.alerts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.system.SelfAlertKind
import dev.nightjar.mast.ui.settings.notifications.SelfAlertPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SharedSelfAlertSwitchesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun switches() = SharedSelfAlertSwitches(
        preferences = lazy { context.getSharedPreferences("test_self_alerts", Context.MODE_PRIVATE) },
        io = Dispatchers.Unconfined,
    )

    @Test
    fun bothSwitchesAreOnByDefault() {
        context.getSharedPreferences("test_self_alerts", Context.MODE_PRIVATE).edit().clear().commit()
        val s = switches()
        assertThat(s.allows(SelfAlertKind.PROTECTION_CHANGES)).isTrue()
        assertThat(s.allows(SelfAlertKind.MONITORING_PROBLEMS)).isTrue()
    }

    @Test
    fun aSwitchIsStoredAndTheGateAndTheScreenSeeIt() = runTest {
        context.getSharedPreferences("test_self_alerts", Context.MODE_PRIVATE).edit().clear().commit()
        val s = switches()
        s.prefs.test {
            assertThat(awaitItem()).isEqualTo(SelfAlertPrefs())
            s.setMonitoringProblems(false)
            assertThat(awaitItem()).isEqualTo(SelfAlertPrefs(monitoringProblems = false))
            assertThat(s.allows(SelfAlertKind.MONITORING_PROBLEMS)).isFalse()
            assertThat(s.allows(SelfAlertKind.PROTECTION_CHANGES)).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anUnreadableFileKeepsBothOn() {
        val s = SharedSelfAlertSwitches(preferences = lazy { null }, io = Dispatchers.Unconfined)
        assertThat(s.allows(SelfAlertKind.PROTECTION_CHANGES)).isTrue()
        assertThat(s.allows(SelfAlertKind.MONITORING_PROBLEMS)).isTrue()
    }
}
