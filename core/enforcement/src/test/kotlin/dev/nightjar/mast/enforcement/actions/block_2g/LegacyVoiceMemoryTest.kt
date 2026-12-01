package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.restore.JournalReverter
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import dev.nightjar.mast.enforcement.runtime.Rig
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.inject.Provider

class LegacyVoiceMemoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Toggles(initial: Map<Int, Boolean>) : RootTogglePort {
        val volte = initial.toMutableMap()
        val writes = mutableListOf<Pair<Int, Boolean>>()

        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = slot?.let { volte[it] }

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
            if (slot == null) return ToggleWrite.NotWritten("refused")
            writes += slot to enabled
            volte[slot] = enabled
            return ToggleWrite.Done
        }
    }

    private val rig = Rig()

    private fun legacyFile(text: String): File = folder.newFile(LegacyVoiceMemory.FILE_NAME).also { it.writeText(text) }

    private fun action(toggles: Toggles) = VolteGuardAction(toggles, RootToggleFeatures.IMS_VOLTE)

    private fun memory(
        file: File,
        toggles: Toggles,
        runtime: Provider<dev.nightjar.mast.enforcement.runtime.EnforcementRuntime> = Provider { rig.runtime },
    ) = LegacyVoiceMemory(file, toggles, rig.journal, runtime, action(toggles), rig.clock, rig.log)

    private fun restoreEverything(toggles: Toggles) = RestoreEverything(
        journal = rig.journal,
        actions = setOf(action(toggles)),
        pause = null,
        log = rig.log,
        reverter = JournalReverter(rig.journal, rig.clock, rig.log),
    )

    @Test
    fun `VoLTE that the old guard left on becomes a committed journal record and nothing is written`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        val toggles = Toggles(mapOf(0 to true))

        assertThat(memory(file, toggles).migrate()).isTrue()

        assertThat(toggles.writes).isEmpty()
        assertThat(toggles.volte[0]).isTrue()
        val record = rig.only()
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.featureId).isEqualTo(VolteGuardAction.FEATURE_ID)
        assertThat(record.mechanism).isEqualTo(VolteGuardAction.MECHANISM)
        assertThat(record.sim).isEqualTo(SimSlot(0))
        assertThat(record.prevValue).isEqualTo(VolteGuardAction.OFF)
        assertThat(record.newValue).isEqualTo(VolteGuardAction.ON)
        assertThat(record.trigger).isEqualTo(LegacyVoiceMemory.TRIGGER)
        assertThat(file.exists()).isFalse()
    }

    @Test
    fun `Restore everything puts VoLTE back to the value of the user after the migration`() = runTest {
        val toggles = Toggles(mapOf(0 to true))
        memory(legacyFile("volte_guard_sim0 0 5=0\n"), toggles).migrate()

        val result = restoreEverything(toggles).restore()

        assertThat(result.items.all { it.status.succeeded }).isTrue()
        assertThat(toggles.volte[0]).isFalse()
        assertThat(toggles.writes).containsExactly(0 to false)
    }

    @Test
    fun `the restore of the voice guard puts VoLTE back to the value of the user after the migration`() = runTest {
        val toggles = Toggles(mapOf(0 to true))
        memory(legacyFile("volte_guard_sim0 0 5=0\n"), toggles).migrate()
        val restore = restoreEverything(toggles)

        val back = VoiceGuardModule.volteRestore(Provider { restore })(0)

        assertThat(back).isTrue()
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `a SIM that already has the old value gets no record`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        val toggles = Toggles(mapOf(0 to false))

        assertThat(memory(file, toggles).migrate()).isTrue()

        assertThat(rig.journal.persisted).isEmpty()
        assertThat(toggles.writes).isEmpty()
        assertThat(file.exists()).isFalse()
    }

    @Test
    fun `a value that cannot be read keeps the file and makes no record`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        val toggles = Toggles(emptyMap())

        assertThat(memory(file, toggles).migrate()).isFalse()

        assertThat(file.exists()).isTrue()
        assertThat(rig.journal.persisted).isEmpty()
    }

    @Test
    fun `a run that stops before the file is deleted makes no second record`() = runTest {
        val text = "volte_guard_sim0 0 5=0\n"
        val toggles = Toggles(mapOf(0 to true))
        assertThat(memory(legacyFile(text), toggles).migrate()).isTrue()

        // The file is back, as if the delete never ran.
        val again = File(folder.root, LegacyVoiceMemory.FILE_NAME).also { it.writeText(text) }
        assertThat(memory(again, toggles).migrate()).isTrue()

        assertThat(rig.journal.persisted).hasSize(1)
        assertThat(again.exists()).isFalse()
        assertThat(toggles.writes).isEmpty()
    }

    @Test
    fun `a run that stops before the record is settled settles the same record on the next start`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        val toggles = Toggles(mapOf(0 to true))
        val crashing = Provider<dev.nightjar.mast.enforcement.runtime.EnforcementRuntime> {
            throw IllegalStateException("process died")
        }

        runCatching { memory(file, toggles, crashing).migrate() }

        assertThat(rig.only().state).isEqualTo(JournalState.BEGUN)
        assertThat(file.exists()).isTrue()

        assertThat(memory(file, toggles).migrate()).isTrue()

        assertThat(rig.journal.persisted).hasSize(1)
        assertThat(rig.only().state).isEqualTo(JournalState.COMMITTED)
        assertThat(file.exists()).isFalse()
    }

    @Test
    fun `the record starts at the time of the file so a later 2G block reverts first`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        val fileMs = rig.clock.wallMs() / 1_000L * 1_000L - 60_000L
        file.setLastModified(fileMs)

        memory(file, Toggles(mapOf(0 to true))).migrate()

        assertThat(rig.only().begunMs).isEqualTo(fileMs)
    }

    @Test
    fun `a file time in the future gives the time now`() = runTest {
        val file = legacyFile("volte_guard_sim0 0 5=0\n")
        file.setLastModified(rig.clock.wallMs() + 3_600_000L)

        memory(file, Toggles(mapOf(0 to true))).migrate()

        assertThat(rig.only().begunMs).isEqualTo(rig.clock.wallMs())
    }

    @Test
    fun `no file means nothing to do`() = runTest {
        val missing = File(folder.root, LegacyVoiceMemory.FILE_NAME)

        assertThat(memory(missing, Toggles(emptyMap())).migrate()).isTrue()
        assertThat(rig.journal.persisted).isEmpty()
    }
}
