package dev.nightjar.mast.app.wiring.capture

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.system.NoticeKey
import dev.nightjar.mast.alerts.system.ResearchKind
import dev.nightjar.mast.alerts.system.SystemNotice
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnDemandCaptureBindingsTest {

    @Test
    fun `research mode is off until the stored switch is read, then follows it`() = runTest {
        val stored = MutableStateFlow(true)
        val flag = StoreResearchModeFlag(enabled = { stored }, scope = backgroundScope, resume = ResumeSignal())
        assertThat(flag.on().value).isFalse()

        runCurrent()
        assertThat(flag.on().value).isTrue()

        stored.value = false
        runCurrent()
        assertThat(flag.on().value).isFalse()
    }

    @Test
    fun `a failing switch counts as off and is read again only at the next resume event`() = runTest {
        var reads = 0
        val stream: () -> Flow<Boolean> = {
            reads++
            val read = reads
            flow {
                emit(true)
                if (read == 1) throw IllegalStateException("synthetic store failure")
                awaitCancellation()
            }
        }
        val resume = ResumeSignal()
        val flag = StoreResearchModeFlag(enabled = stream, scope = backgroundScope, resume = resume)
        runCurrent()
        assertThat(flag.on().value).isFalse()
        assertThat(reads).isEqualTo(1)

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(reads).isEqualTo(1)

        resume.fire()
        runCurrent()
        assertThat(reads).isEqualTo(2)
        assertThat(flag.on().value).isTrue()
    }

    @Test
    fun `the capture notice posts and removes the research capture notice`() {
        val posted = mutableListOf<SystemNotice>()
        val removed = mutableListOf<NoticeKey>()
        val notice = ResearchCaptureNotice(post = { posted += it }, cancel = { removed += it })

        notice.show(endsAtMs = 60_000L)
        notice.hide()

        assertThat(posted).containsExactly(SystemNotice.ResearchActive(ResearchKind.CAPTURE))
        assertThat(removed).containsExactly(NoticeKey.Research(ResearchKind.CAPTURE))
    }

    @Test
    fun `a notice failure never reaches the capture`() {
        val notice = ResearchCaptureNotice(
            post = { throw IllegalStateException("synthetic post failure") },
            cancel = { throw IllegalStateException("synthetic cancel failure") },
        )

        notice.show(endsAtMs = 60_000L)
        notice.hide()
    }
}
