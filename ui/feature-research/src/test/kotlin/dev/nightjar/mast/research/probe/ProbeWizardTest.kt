package dev.nightjar.mast.research.probe

import android.net.Uri
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.nv.ResearchAuditLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProbeWizardTest {
    /** Records every command. A write would show here. */
    private class FakeBridge(private val hangOn: ProbeCommand? = null) : ProbeBridge {
        val commands = mutableListOf<ProbeCommand>()
        override suspend fun query(command: ProbeCommand): ProbeAnswer {
            commands += command
            if (command == hangOn) awaitCancellation()
            return when (command) {
                ProbeCommand.LIST_QRTR_SERVICES -> ProbeAnswer(
                    true,
                    mapOf("services" to "nas,dms,uim", "nv_allowlist" to "/nv/x"),
                    listOf(ProbeCapability("qmi.nas.read", "L1", true, null)),
                )
                ProbeCommand.DIAG_VERSION_QUERY -> ProbeAnswer(
                    false,
                    emptyMap(),
                    listOf(ProbeCapability("diag.log.read", "L1", false, "DIAG node is closed")),
                )
                ProbeCommand.LIST_EFS_ROOT -> throw IllegalStateException("bridge down")
                else -> ProbeAnswer(true, mapOf("present" to "true"), emptyList())
            }
        }
    }

    private class Audit : ResearchAuditLog {
        val rows = mutableListOf<Triple<String, String, Boolean>>()
        override suspend fun record(tool: String, target: String, isWrite: Boolean) {
            rows += Triple(tool, target, isWrite)
        }
    }

    private val device = DeviceFacts("Test", "Lab \"phone\"", 34)

    private fun vm(bridge: ProbeBridge?, audit: ResearchAuditLog? = null, saved: MutableList<String> = mutableListOf()) =
        ProbeWizardViewModel(
            Optional.ofNullable(bridge),
            Optional.empty(),
            Optional.ofNullable(audit),
            ProfileDocumentWriter { _, text -> saved += text; true },
            device,
            Dispatchers.Unconfined,
        )

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun aFullRunSendsOnlyReadCommandsAndAuditsOneRead() = runTest {
        val bridge = FakeBridge()
        val audit = Audit()
        val model = vm(bridge, audit)
        model.uiState.test {
            model.next()
            val state = expectMostRecentItem()
            assertThat(state.page).isEqualTo(WizardPage.RUN)
            assertThat(state.finished).isTrue()
            assertThat(state.rows.map { it.status }).containsExactly(
                StepStatus.FOUND,
                StepStatus.NOT_FOUND,
                StepStatus.FOUND,
                StepStatus.FOUND,
                StepStatus.FAILED,
                StepStatus.FOUND,
            ).inOrder()
        }
        assertThat(bridge.commands).containsExactlyElementsIn(ProbeCommand.entries).inOrder()
        assertThat(bridge.commands.count { it.isWrite }).isEqualTo(0)
        assertThat(audit.rows).containsExactly(Triple("probe", "capability_probe", false))
    }

    @Test
    fun theDraftNeverHasAnNvAllowListAndQuotesValues() = runTest {
        val model = vm(FakeBridge())
        model.uiState.test {
            model.next()
            val state = expectMostRecentItem()
            assertThat(state.yaml).doesNotContain("nv_allowlist:")
            assertThat(state.yaml).contains("model: \"Lab \\\"phone\\\"\"")
            assertThat(state.yaml).contains("services: \"nas,dms,uim\"")
            assertThat(state.builtInIssues).isEmpty()
            assertThat(state.capabilities.map { it.id }).containsExactly("diag.log.read", "qmi.nas.read").inOrder()
            assertThat(state.capabilities.first().reason).isEqualTo("DIAG node is closed")
        }
    }

    @Test
    fun aHungStepTimesOutAndTheRunContinues() = runTest {
        val bridge = FakeBridge(hangOn = ProbeCommand.READ_IRADIO_VERSION)
        val model = vm(bridge)
        model.uiState.test {
            model.next()
            advanceTimeBy(ProbeWizardViewModel.STEP_TIMEOUT_MS + 1)
            val state = expectMostRecentItem()
            assertThat(state.finished).isTrue()
            assertThat(state.rows.first { it.step == ProbeStep.IRADIO_VERSION }.status).isEqualTo(StepStatus.FAILED)
        }
    }

    @Test
    fun pagesMoveForwardAndBackAndSaveWritesTheDraft() = runTest {
        val saved = mutableListOf<String>()
        val model = vm(FakeBridge(), saved = saved)
        model.uiState.test {
            repeat(4) { model.next() }
            assertThat(expectMostRecentItem().page).isEqualTo(WizardPage.SAVE)
            model.save(Uri.parse("content://test/doc"))
            assertThat(expectMostRecentItem().save).isEqualTo(SaveState.SAVED)
            assertThat(model.previous()).isTrue()
            assertThat(expectMostRecentItem().page).isEqualTo(WizardPage.DRAFT)
            repeat(3) { model.previous() }
            assertThat(model.previous()).isFalse()
            assertThat(expectMostRecentItem().page).isEqualTo(WizardPage.INTRO)
        }
        assertThat(saved.single()).startsWith("# Draft device profile")
    }

    @Test
    fun withoutTheBridgeTheProbeCannotStart() = runTest {
        val model = vm(null)
        model.uiState.test {
            model.next()
            val state = expectMostRecentItem()
            assertThat(state.available).isFalse()
            assertThat(state.page).isEqualTo(WizardPage.INTRO)
        }
    }

    @Test
    fun theBuiltInCheckFindsAnNvAllowList() {
        val issues = ProfileDraft.builtInIssues("nv_allowlist:\n  - /nv/x\n", DeviceFacts("a", "", 34), emptyList())
        assertThat(issues).containsExactly(BuiltInIssue.HAS_NV_ALLOWLIST, BuiltInIssue.NO_MODEL, BuiltInIssue.NO_CAPABILITIES)
    }
}
