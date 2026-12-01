package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.probe.draft.J.a
import dev.nightjar.mast.dal.registry.probe.draft.J.b
import dev.nightjar.mast.dal.registry.probe.draft.J.n
import dev.nightjar.mast.dal.registry.probe.draft.J.s
import dev.nightjar.mast.dal.registry.probe.draft.J.texts
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DraftOutputTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val result = DraftResult(
        json = "{\"format\": 1}\n",
        profileId = "testmaker-tm-1",
        warnings = listOf(DraftWarning.F3_MAP_MISSING),
        bridgeTrusted = true,
    )

    @Test
    fun `a finished run writes the draft and the status done`() {
        val output = DraftOutput(temp.root.resolve("probe"))
        output.markRunning(1_000L)

        output.writeDone(result)

        assertThat(output.draftFile.readText()).isEqualTo(result.json)
        val status = J.parse(output.statusFile.readText())
        assertThat(status.s("state")).isEqualTo(DraftOutput.STATE_DONE)
        assertThat(status.s("profile")).isEqualTo("testmaker-tm-1")
        assertThat(status.b("bridge_trusted")).isTrue()
        assertThat(status.a("warnings").texts()).containsExactly("f3_map_missing")
        assertThat(temp.root.resolve("probe").list()!!.toList())
            .containsExactly(DraftOutput.DRAFT_FILE, DraftOutput.STATUS_FILE)
    }

    @Test
    fun `a new run removes the draft of the last run`() {
        val output = DraftOutput(temp.root)
        output.writeDone(result)

        output.markRunning(2_000L)

        assertThat(output.draftFile.exists()).isFalse()
        val status = J.parse(output.statusFile.readText())
        assertThat(status.s("state")).isEqualTo(DraftOutput.STATE_RUNNING)
        assertThat(status.n("started_at_ms")).isEqualTo(2_000L)
    }

    @Test
    fun `a failed run writes a clean reason and no draft`() {
        val output = DraftOutput(temp.root)
        output.writeDone(result)

        assertThat(output.writeFailed("Illegal State/Exception!")).isTrue()

        assertThat(output.draftFile.exists()).isFalse()
        val status = J.parse(output.statusFile.readText())
        assertThat(status.s("state")).isEqualTo(DraftOutput.STATE_FAILED)
        assertThat(status.s("reason")).isEqualTo("illegal_state_exception")
    }

    @Test
    fun `a failure that cannot be written returns false and does not throw`() {
        val blocker = temp.newFile("not-a-dir")

        assertThat(DraftOutput(blocker).writeFailed("timeout")).isFalse()
    }

    @Test
    fun `reasons are short lower case keys`() {
        assertThat(DraftOutput.cleanReason("")).isEqualTo("unknown")
        assertThat(DraftOutput.cleanReason("!!!")).isEqualTo("unknown")
        assertThat(DraftOutput.cleanReason("x".repeat(100))).hasLength(64)
    }
}
