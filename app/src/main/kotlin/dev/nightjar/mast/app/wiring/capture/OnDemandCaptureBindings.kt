package dev.nightjar.mast.app.wiring.capture

import dev.nightjar.mast.alerts.system.NoticeKey
import dev.nightjar.mast.alerts.system.ResearchKind
import dev.nightjar.mast.alerts.system.SystemNotice
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.recorder.capture.CaptureNotice
import dev.nightjar.mast.recorder.capture.ResearchModeFlag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The research mode switch of the Research screen as a [ResearchModeFlag].
 *
 * - The value is false until the stored switch is read, so an unknown state never starts a capture.
 * - When the stored switch cannot be read, or its stream ends, the value goes back to false and the
 *   stream is read again at the next [resume] event, never on a timer.
 *
 * @param enabled the stored research mode switch. Called again after each failure.
 * @param resume the events after which a failed or ended stream is read again.
 */
class StoreResearchModeFlag(
    private val enabled: () -> Flow<Boolean>,
    scope: CoroutineScope,
    private val resume: ResumeSignal,
) : ResearchModeFlag {
    private val state = MutableStateFlow(false)

    init {
        scope.launch {
            resume.runOnEachEvent(
                onFailure = { e -> NjLog.w(TAG, "The research mode switch cannot be read. It counts as off.", e) },
            ) {
                try {
                    enabled().collect { state.value = it }
                } finally {
                    // A switch that cannot be read, or whose stream ended, counts as off.
                    state.value = false
                }
            }
        }
    }

    override fun on(): StateFlow<Boolean> = state.asStateFlow()

    companion object {
        private const val TAG: String = "StoreResearchModeFlag"
    }
}

/**
 * The notice of an on-demand capture, shown as the research capture notice of the alerts module.
 *
 * The research notice has no end time, so [show] posts the same notice for every end time. Both
 * calls never throw: a notice that cannot show does not stop the capture, and the Research screen
 * still shows it.
 *
 * @param post posts a system notice (the alerts module's system notices).
 * @param cancel removes the system notice with a key.
 */
class ResearchCaptureNotice(
    private val post: (SystemNotice) -> Unit,
    private val cancel: (NoticeKey) -> Unit,
) : CaptureNotice {

    override fun show(endsAtMs: Long) {
        guarded("shown") { post(SystemNotice.ResearchActive(ResearchKind.CAPTURE)) }
    }

    override fun hide() {
        guarded("removed") { cancel(NoticeKey.Research(ResearchKind.CAPTURE)) }
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The capture notice cannot be $what.", e)
        }
    }

    private companion object {
        const val TAG: String = "ResearchCaptureNotice"
    }
}
