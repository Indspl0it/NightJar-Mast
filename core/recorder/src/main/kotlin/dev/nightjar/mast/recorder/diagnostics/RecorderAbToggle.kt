package dev.nightjar.mast.recorder.diagnostics

import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest

/**
 * The recorder mode of a battery A/B run. Only a debug build reads it. A release build always
 * runs [FULL].
 */
enum class RecorderAbMode {
    /** The full recorder runs. This is the normal state and the default. */
    FULL,

    /** Every recorder component runs except the location sampler. */
    NO_LOCATION,

    /** No recorder component runs and no heartbeat is written, as when monitoring is off. */
    OFF,
}

/** The preference of the battery A/B toggle. */
object RecorderDiagnosticsPrefs {
    /** The recorder mode of a debug build. A stored text that no mode matches reads as [RecorderAbMode.FULL]. */
    val AB_MODE: PrefKey<RecorderAbMode> =
        PrefKey("recorder.debug.ab_mode", RecorderAbMode.FULL, PrefCodec.enumOf(RecorderAbMode.entries))
}

/**
 * The debug-build toggle for the battery A/B runs. It turns off the recorder sinks, so a run with
 * the recorder and a run without it can be compared on the same phone.
 *
 * - [RecorderAbMode.OFF] makes the monitoring flow false. The recorder controller then stops every
 *   component and the heartbeat, and writes the normal stop heartbeat, so no gap is reported.
 * - [RecorderAbMode.NO_LOCATION] stops only the components in [LOCATION_COMPONENTS]. The cost of
 *   the location sampler is the difference between a [RecorderAbMode.FULL] run and this run.
 * - In a release build ([debugBuild] false) the toggle does nothing: the mode is always
 *   [RecorderAbMode.FULL], the stored value is not read and [setMode] changes nothing.
 * - A preference that fails reads as [RecorderAbMode.FULL]: an unknown state never turns the
 *   recorder off.
 *
 * @param preferences where the mode is kept.
 * @param debugBuild true only in a debuggable build.
 */
class RecorderAbToggle(
    private val preferences: PreferenceStore,
    val debugBuild: Boolean,
) {
    /** The mode now. Always [RecorderAbMode.FULL] in a release build. */
    val mode: Flow<RecorderAbMode> =
        if (!debugBuild) {
            flowOf(RecorderAbMode.FULL)
        } else {
            preferences.get(RecorderDiagnosticsPrefs.AB_MODE)
                .catch { emit(RecorderAbMode.FULL) }
                .distinctUntilChanged()
        }

    /**
     * Keeps [mode] for the next runs. Returns false and changes nothing in a release build, or when
     * the preference cannot be written.
     */
    suspend fun setMode(mode: RecorderAbMode): Boolean {
        if (!debugBuild) return false
        return try {
            preferences.set(RecorderDiagnosticsPrefs.AB_MODE, mode)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            false
        }
    }

    /**
     * The monitoring flow for the recorder controller: [monitoringOn] while the mode is not
     * [RecorderAbMode.OFF], else false. The user setting still wins: monitoring off stays off.
     * An error of [monitoringOn] goes to the controller, which keeps the last setting.
     */
    fun monitoring(monitoringOn: Flow<Boolean>): Flow<Boolean> =
        if (!debugBuild) {
            monitoringOn
        } else {
            combine(monitoringOn, mode) { on, current -> on && current != RecorderAbMode.OFF }
                .distinctUntilChanged()
        }

    /**
     * The components for the recorder controller. In a debug build each component in
     * [LOCATION_COMPONENTS] runs only while the mode is [RecorderAbMode.FULL]. The other components
     * and every component of a release build stay as they are.
     */
    fun gate(components: Collection<RecorderComponent>): List<RecorderComponent> =
        if (!debugBuild) {
            components.toList()
        } else {
            components.map { component ->
                if (component.name in LOCATION_COMPONENTS) GatedComponent(component, mode) else component
            }
        }

    companion object {
        /** The names of the components that a [RecorderAbMode.NO_LOCATION] run stops. */
        val LOCATION_COMPONENTS: Set<String> = setOf("location_sampler")
    }
}

/**
 * Runs [inner] only while [mode] is [RecorderAbMode.FULL]. A change to another mode cancels
 * [inner]; a change back starts it again.
 *
 * - [inner] that returns is done, as the [RecorderComponent] contract says: this component returns
 *   too and the controller does not start it again in this session.
 * - [inner] that throws makes this component throw, so the controller restarts it after a back-off.
 */
internal class GatedComponent(
    private val inner: RecorderComponent,
    private val mode: Flow<RecorderAbMode>,
) : RecorderComponent {
    override val name: String get() = inner.name

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun run() {
        mode.map { it == RecorderAbMode.FULL }
            .distinctUntilChanged()
            .transformLatest { on ->
                if (!on) awaitCancellation()
                inner.run()
                emit(Unit)
            }
            .first()
    }
}
