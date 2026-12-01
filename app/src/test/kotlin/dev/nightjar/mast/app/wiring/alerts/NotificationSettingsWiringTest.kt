package dev.nightjar.mast.app.wiring.alerts

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.mute.MuteRecord
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.alerts.settings.AlertTogglePrefs
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.ui.settings.notifications.MutedAnalyzer
import dev.nightjar.mast.ui.settings.notifications.NotificationPrefs
import dev.nightjar.mast.ui.settings.notifications.WorthALookMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Test

class NotificationSettingsWiringTest {

    private class MemoryPreferences : PreferenceStore {
        val texts = MutableStateFlow<Map<String, String>>(emptyMap())

        override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            texts.value = texts.value + (key.name to key.codec.encode(value))
        }
    }

    @Test
    fun theScreenSwitchesReachThePipelineSettings() = runTest {
        val preferences = MemoryPreferences()
        val screen = PreferenceAlertNotificationStore(preferences)
        val pipeline = alertSettingsWithSwitches(flowOf(AlertSettings(frequency = AlertFrequency.FEWER)), preferences)

        assertThat(screen.prefs.first()).isEqualTo(NotificationPrefs())
        assertThat(pipeline.first()).isEqualTo(AlertSettings(frequency = AlertFrequency.FEWER))

        screen.setLikelyAttack(false)
        screen.setWorthALook(WorthALookMode.DIGEST)
        screen.setBackToNormal(false)

        assertThat(screen.prefs.first()).isEqualTo(NotificationPrefs(false, WorthALookMode.DIGEST, false))
        assertThat(pipeline.first()).isEqualTo(
            AlertSettings(
                frequency = AlertFrequency.FEWER,
                likelyAttackNotify = false,
                worthALookDigest = true,
                backToNormalNotify = false,
            ),
        )
        assertThat(preferences.texts.value[AlertTogglePrefs.WORTH_A_LOOK.name]).isEqualTo(AlertTogglePrefs.WORTH_DIGEST)
    }

    @Test
    fun mutesBecomeOneLinePerSignal() {
        val active = ActiveMutes(
            known = true,
            mutes = listOf(
                MuteRecord(id = 1, signalId = "auth-failure-burst", sim = null, mutedMs = 10, untilMs = 100, source = MuteSource.SETTINGS),
                MuteRecord(id = 2, signalId = "auth-failure-burst", sim = null, mutedMs = 20, untilMs = 300, source = MuteSource.SETTINGS),
                MuteRecord(id = 3, signalId = "identity-request.imsi", sim = null, mutedMs = 30, untilMs = null, source = MuteSource.SETTINGS),
                MuteRecord(id = 4, signalId = "identity-request.imsi", sim = null, mutedMs = 40, untilMs = 500, source = MuteSource.SETTINGS),
            ),
        )
        val lines = MuteRepositorySource.linesOf(active, 50) { "T:$it" }
        assertThat(lines).containsExactly(
            MutedAnalyzer("auth-failure-burst", "T:auth-failure-burst", 300),
            MutedAnalyzer("identity-request.imsi", "T:identity-request.imsi", null),
        ).inOrder()
        assertThat(MuteRepositorySource.linesOf(ActiveMutes.UNKNOWN, 50) { it }).isEmpty()
    }

    @Test
    fun aMuteThatEndedIsLeftOutAtListTimeWithNoTimer() {
        val active = ActiveMutes(
            known = true,
            mutes = listOf(
                MuteRecord(id = 1, signalId = "auth-failure-burst", sim = null, mutedMs = 10, untilMs = 100, source = MuteSource.SETTINGS),
                MuteRecord(id = 4, signalId = "identity-request.imsi", sim = null, mutedMs = 40, untilMs = 500, source = MuteSource.SETTINGS),
            ),
        )
        assertThat(MuteRepositorySource.linesOf(active, 100) { it }.map { it.analyzerId })
            .containsExactly("identity-request.imsi")
        assertThat(MuteRepositorySource.linesOf(active, 500) { it }).isEmpty()
    }

    @Test
    fun titleResourceNameFollowsTheAnalyzerStrings() {
        assertThat(MuteRepositorySource.titleResourceName("auth-failure-burst")).isEqualTo("auth_failure_burst_title")
        assertThat(MuteRepositorySource.titleResourceName("identity-request.imsi")).isEqualTo("identity_request_title")
    }
}
