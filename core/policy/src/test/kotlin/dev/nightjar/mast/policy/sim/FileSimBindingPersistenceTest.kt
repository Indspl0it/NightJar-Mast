package dev.nightjar.mast.policy.sim

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSimBindingPersistenceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val cardA = "a".repeat(32)
    private val cardB = "b".repeat(32)

    @Test
    fun aSavedStateLoadsBackTheSame() = runTest {
        val file = File(folder.root, "policy/sim_bindings.json")
        val persistence = FileSimBindingPersistence(file, StandardTestDispatcher(testScheduler))
        val state = SimBindingState(
            bindings = mapOf(SimSlot(0) to cardA, SimSlot(1) to null),
            records = mapOf(
                cardA to SimPolicyRecord(Level.WATCH, mapOf("block_2g" to FeatureValue.Off), 10L),
                cardB to SimPolicyRecord(Level.LOCKDOWN, emptyMap(), 20L),
            ),
        )

        persistence.save(state)

        assertThat(persistence.load()).isEqualTo(state)
        assertThat(file.readText()).doesNotContain("iccid")
    }

    @Test
    fun aMissingFileReadsAsNothingStored() = runTest {
        val persistence = FileSimBindingPersistence(File(folder.root, "none.json"), StandardTestDispatcher(testScheduler))

        assertThat(persistence.load()).isNull()
    }

    @Test
    fun aFileThatIsNotValidReadsAsNothingStored() = runTest {
        val file = folder.newFile("broken.json").apply { writeText("{ not json") }

        assertThat(FileSimBindingPersistence(file, StandardTestDispatcher(testScheduler)).load()).isNull()
    }

    @Test
    fun aFileThatIsTooLargeIsIgnored() = runTest {
        val file = folder.newFile("large.json").apply { writeText(" ".repeat((FileSimBindingPersistence.MAX_FILE_BYTES + 1).toInt())) }

        assertThat(FileSimBindingPersistence(file, StandardTestDispatcher(testScheduler)).load()).isNull()
    }

    @Test
    fun invalidEntriesAreSkipped() = runTest {
        val file = folder.newFile("mixed.json")
        file.writeText(
            """
            {
              "bindings": { "0": "$cardA", "1": "", "-1": "$cardB", "x": "$cardB", "2": "not-a-hash", "99": "$cardB" },
              "records": {
                "$cardA": { "level": "guard", "overrides": { "block_2g": "on", "Bad Key": "on", "block_3g": "bogus" }, "last_seen_ms": 5 },
                "$cardB": { "level": "unknown" },
                "short": { "level": "guard" }
              }
            }
            """.trimIndent(),
        )

        val state = FileSimBindingPersistence(file, StandardTestDispatcher(testScheduler)).load()!!

        assertThat(state.bindings).containsExactly(SimSlot(0), cardA, SimSlot(1), null)
        assertThat(state.records.keys).containsExactly(cardA)
        assertThat(state.records.getValue(cardA).overrides).containsExactly("block_2g", FeatureValue.On)
    }
}
