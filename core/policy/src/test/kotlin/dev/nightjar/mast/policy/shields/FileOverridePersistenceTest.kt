package dev.nightjar.mast.policy.shields

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileOverridePersistenceTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `overrides read back and a missing file reads as none`() = runTest {
        val file = File(folder.root, "policy/overrides.json")
        val persistence = FileOverridePersistence(file, Dispatchers.Unconfined)
        assertThat(persistence.load()).isEmpty()
        val overrides = mapOf(
            SimSlot(0) to mapOf("block_3g" to FeatureValue.On, "unknown_towers" to FeatureValue.IntervalHours(6)),
            SimSlot.DEVICE to mapOf("telemetry_firewall" to FeatureValue.Off),
        )
        persistence.save(overrides)
        assertThat(FileOverridePersistence(file, Dispatchers.Unconfined).load()).isEqualTo(overrides)
    }

    @Test
    fun `bad slots, keys and values are skipped and a damaged file reads as none`() = runTest {
        val file = folder.newFile("overrides.json")
        val persistence = FileOverridePersistence(file, Dispatchers.Unconfined)
        file.writeText(
            """{"0": {"block_3g": "on", "Bad Key": "on", "block_2g": "sometimes"}, "-5": {"block_3g": "on"},""" +
                """ "x": {"block_3g": "on"}, "1": {"block_2g": "maybe"}}""",
        )
        assertThat(persistence.load()).isEqualTo(mapOf(SimSlot(0) to mapOf("block_3g" to FeatureValue.On)))
        file.writeText("{\"0\": [")
        assertThat(persistence.load()).isEmpty()
        file.writeText("{\"0\": {\"a\": \"" + "x".repeat(70_000) + "\"}}")
        assertThat(persistence.load()).isEmpty()
    }

    @Test
    fun `the store keeps at most the limits`() {
        val perSim = (0 until ShieldOverrideStore.MAX_OVERRIDES_PER_SIM + 5).associate { "f_$it" to FeatureValue.On }
        val many = (0 until ShieldOverrideStore.MAX_SIMS + 3).associate { slot -> SimSlot(slot) to perSim }
        val kept = ShieldOverrideStore.sanitize(many)
        assertThat(kept).hasSize(ShieldOverrideStore.MAX_SIMS)
        assertThat(kept.values.all { it.size == ShieldOverrideStore.MAX_OVERRIDES_PER_SIM }).isTrue()
    }
}
