package dev.nightjar.mast.alerts.channel

import android.app.NotificationManager
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AlertChannelsTest {

    private class FakeSink : ChannelSink {
        val created = mutableMapOf<String, AlertChannelSpec>()
        var calls = 0

        override fun create(spec: AlertChannelSpec) {
            calls++
            // The system keeps the first channel with an ID.
            created.putIfAbsent(spec.id, spec)
        }
    }

    private fun importanceOf(id: String): Int =
        AlertChannels.all.single { it.id == id }.importance

    @Test
    fun firstStartCreatesTheNineChannels() {
        val sink = FakeSink()
        ChannelRegistrar(sink).registerAll()
        assertThat(sink.created.keys).containsExactly(
            "nj_likely", "nj_worth", "nj_normal", "nj_digest", "nj_protection",
            "nj_health", "nj_monitoring", "nj_research", "nj_exports",
        )
    }

    @Test
    fun channelIdsAreFrozenLiterals() {
        assertThat(AlertChannels.all.map { it.id }).containsExactly(
            AlertChannelId.LIKELY, AlertChannelId.WORTH, AlertChannelId.NORMAL,
            AlertChannelId.DIGEST, AlertChannelId.PROTECTION,
            AlertChannelId.HEALTH, AlertChannelId.MONITORING, AlertChannelId.RESEARCH,
            AlertChannelId.EXPORTS,
        )
        assertThat(AlertChannelId.LIKELY).isEqualTo("nj_likely")
        assertThat(AlertChannelId.EXPORTS).isEqualTo("nj_exports")
    }

    @Test
    fun channelIdsAreUnique() {
        assertThat(AlertChannels.all.map { it.id }).containsNoDuplicates()
    }

    @Test
    fun importanceMatchesTheChannelTable() {
        assertThat(importanceOf("nj_likely")).isEqualTo(NotificationManager.IMPORTANCE_HIGH)
        assertThat(importanceOf("nj_monitoring")).isEqualTo(NotificationManager.IMPORTANCE_MIN)
        listOf("nj_worth", "nj_normal", "nj_digest", "nj_protection", "nj_health", "nj_research", "nj_exports")
            .forEach { assertThat(importanceOf(it)).isEqualTo(NotificationManager.IMPORTANCE_LOW) }
    }

    @Test
    fun onlyHeadsUpChannelsMakeSound() {
        val loud = AlertChannels.all
            .filter { it.loudness == ChannelLoudness.DEFAULT_SOUND_AND_VIBRATION }
            .map { it.id }
        assertThat(loud).containsExactly("nj_likely")
    }

    @Test
    fun everyChannelHasNameAndDescription() {
        AlertChannels.all.forEach {
            assertThat(it.nameRes).isNotEqualTo(0)
            assertThat(it.descriptionRes).isNotEqualTo(0)
        }
    }

    @Test
    fun registeringTwiceKeepsTheSameNineChannels() {
        val sink = FakeSink()
        val registrar = ChannelRegistrar(sink)
        registrar.registerAll()
        val first = sink.created.toMap()
        registrar.registerAll()
        assertThat(sink.created).isEqualTo(first)
        assertThat(sink.created).hasSize(9)
        assertThat(sink.calls).isEqualTo(18)
    }

    @Test
    fun simGroupKeyIsStablePerSlot() {
        assertThat(AlertGroupKey.forSim(0)).isEqualTo("nj_sim_0")
        assertThat(AlertGroupKey.forSim(1)).isEqualTo("nj_sim_1")
        assertThat(AlertGroupKey.forSim(0)).isNotEqualTo(AlertGroupKey.forSim(1))
    }
}
