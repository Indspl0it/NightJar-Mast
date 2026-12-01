package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.probe.DeviceFacts
import dev.nightjar.mast.research.probe.ProbeCapability
import dev.nightjar.mast.research.probe.ProbeStep
import dev.nightjar.mast.research.probe.ProfileDraft
import org.junit.Test

class DraftProfileLinterTest {
    private val linter = DraftProfileLinter()

    private fun draft(capabilities: List<ProbeCapability>) = ProfileDraft.yaml(
        device = DeviceFacts("Maker", "Model X", 34),
        facts = mapOf(ProbeStep.DIAG_REACH to mapOf("diag_reachable" to "true")),
        capabilities = capabilities,
    )

    @Test
    fun `a draft from the wizard has no issue`() {
        val yaml = draft(listOf(ProbeCapability("diag.read", "L1", true, null)))
        assertThat(linter.lint(yaml)).isEmpty()
    }

    @Test
    fun `a repeated capability is an error`() {
        val cap = ProbeCapability("diag.read", "L1", true, null)
        val issues = linter.lint(draft(listOf(cap, cap)))
        assertThat(issues.filter { it.error }.map { it.message }).contains("The capability \"diag.read\" appears more than once.")
    }

    @Test
    fun `a missing section is an error`() {
        val issues = linter.lint("schema: 1\ndevice:\n  model: \"x\"\n")
        assertThat(issues.map { it.message }).contains("The draft has no \"probe\" section.")
        assertThat(issues.all { it.error }).isTrue()
    }

    @Test
    fun `a tab and a long digit string are reported`() {
        val yaml = draft(listOf(ProbeCapability("a", "L0", true, "001010000000001")))
        assertThat(linter.lint(yaml).filter { !it.error }).hasSize(1)
        assertThat(linter.lint("schema: 1\n\tdevice:").any { it.error && "tab" in it.message }).isTrue()
    }
}
