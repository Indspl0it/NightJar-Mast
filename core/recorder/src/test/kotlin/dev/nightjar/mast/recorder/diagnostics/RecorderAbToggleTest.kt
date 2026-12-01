package dev.nightjar.mast.recorder.diagnostics

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakePreferenceStore
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderAbToggleTest {
    private class Probe(override val name: String, private val finish: Boolean = false) : RecorderComponent {
        var starts = 0
        var running = false
        override suspend fun run() {
            starts++
            running = true
            try {
                if (!finish) awaitCancellation()
            } finally {
                running = false
            }
        }
    }

    private class Failing(override val name: String) : RecorderComponent {
        override suspend fun run() = throw IOException("no fix source")
    }

    private class BrokenStore : PreferenceStore {
        override fun <T> get(key: PrefKey<T>): Flow<T> = flow { throw IOException("store closed") }
        override suspend fun <T> set(key: PrefKey<T>, value: T) = throw IOException("store closed")
    }

    @Test
    fun aReleaseBuildIgnoresTheStoredModeAndCannotChangeIt() = runTest {
        val prefs = FakePreferenceStore()
        prefs.set(RecorderDiagnosticsPrefs.AB_MODE, RecorderAbMode.OFF)
        val toggle = RecorderAbToggle(prefs, debugBuild = false)

        assertThat(toggle.mode.first()).isEqualTo(RecorderAbMode.FULL)
        assertThat(toggle.monitoring(MutableStateFlow(true)).first()).isTrue()
        assertThat(toggle.setMode(RecorderAbMode.NO_LOCATION)).isFalse()
        assertThat(prefs.stored[RecorderDiagnosticsPrefs.AB_MODE.name]).isEqualTo("OFF")

        val location = Probe("location_sampler")
        assertThat(toggle.gate(listOf(location)).single()).isSameInstanceAs(location)
    }

    @Test
    fun offTurnsMonitoringOffAndFullTurnsItBackOn() = runTest {
        val prefs = FakePreferenceStore()
        val toggle = RecorderAbToggle(prefs, debugBuild = true)
        val userSetting = MutableStateFlow(true)
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { toggle.monitoring(userSetting).collect { seen += it } }
        runCurrent()

        assertThat(toggle.setMode(RecorderAbMode.OFF)).isTrue()
        runCurrent()
        assertThat(toggle.setMode(RecorderAbMode.FULL)).isTrue()
        runCurrent()

        assertThat(seen).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun theUserSettingOffStaysOffInEveryMode() = runTest {
        val prefs = FakePreferenceStore()
        val toggle = RecorderAbToggle(prefs, debugBuild = true)
        for (mode in RecorderAbMode.entries) {
            toggle.setMode(mode)
            assertThat(toggle.monitoring(MutableStateFlow(false)).first()).isFalse()
        }
        toggle.setMode(RecorderAbMode.NO_LOCATION)
        assertThat(toggle.monitoring(MutableStateFlow(true)).first()).isTrue()
    }

    @Test
    fun anUnknownStoredTextOrAFailedStoreReadsAsFull() = runTest {
        val prefs = FakePreferenceStore()
        prefs.setRaw(RecorderDiagnosticsPrefs.AB_MODE.name, "SOMETHING")
        assertThat(RecorderAbToggle(prefs, debugBuild = true).mode.first()).isEqualTo(RecorderAbMode.FULL)

        val broken = RecorderAbToggle(BrokenStore(), debugBuild = true)
        assertThat(broken.mode.first()).isEqualTo(RecorderAbMode.FULL)
        assertThat(broken.monitoring(MutableStateFlow(true)).first()).isTrue()
        assertThat(broken.setMode(RecorderAbMode.OFF)).isFalse()
    }

    @Test
    fun noLocationStopsOnlyTheLocationSamplerAndFullStartsItAgain() = runTest {
        val prefs = FakePreferenceStore()
        val toggle = RecorderAbToggle(prefs, debugBuild = true)
        val location = Probe("location_sampler")
        val serving = Probe("serving_cell_sampler")
        val gated = toggle.gate(listOf(location, serving))
        assertThat(gated[1]).isSameInstanceAs(serving)
        assertThat(gated[0].name).isEqualTo("location_sampler")

        backgroundScope.launch { gated[0].run() }
        runCurrent()
        assertThat(location.running).isTrue()

        toggle.setMode(RecorderAbMode.NO_LOCATION)
        runCurrent()
        assertThat(location.running).isFalse()

        toggle.setMode(RecorderAbMode.FULL)
        runCurrent()
        assertThat(location.running).isTrue()
        assertThat(location.starts).isEqualTo(2)
    }

    @Test
    fun aGatedComponentThatReturnsIsDoneAndOneThatThrowsFails() = runTest {
        val prefs = FakePreferenceStore()
        val toggle = RecorderAbToggle(prefs, debugBuild = true)
        val done = Probe("location_sampler", finish = true)

        toggle.gate(listOf(done)).single().run()
        assertThat(done.starts).isEqualTo(1)

        assertFailsWith<IOException> { toggle.gate(listOf(Failing("location_sampler"))).single().run() }
    }

    @Test
    fun theAdbModeTextIsParsedStrictly() {
        assertThat(parseMode("off")).isEqualTo(RecorderAbMode.OFF)
        assertThat(parseMode(" no_location ")).isEqualTo(RecorderAbMode.NO_LOCATION)
        assertThat(parseMode("FULL")).isEqualTo(RecorderAbMode.FULL)
        assertThat(parseMode("half")).isNull()
        assertThat(parseMode("")).isNull()
        assertThat(parseMode(null)).isNull()
    }
}
