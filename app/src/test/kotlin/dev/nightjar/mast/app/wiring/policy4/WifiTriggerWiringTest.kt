package dev.nightjar.mast.app.wiring.policy4

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.policy.triggers.wifi.WifiLink
import dev.nightjar.mast.policy.triggers.wifi.WifiLinkSource
import dev.nightjar.mast.policy.triggers.wifi.WifiTrustedTrigger
import dev.nightjar.mast.policy.triggers.wifi.WifiUntrustedTrigger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The Wi-Fi triggers as the app wires them: both join the trigger set with their own IDs and one
 * shared monitor, and the monitor stores only hashes. All values are synthetic.
 */
class WifiTriggerWiringTest {
    private val links = MutableStateFlow<WifiLink>(WifiLink.Disconnected)
    private val store = MemoryWifiStore()

    private fun TestScope.monitor() = WifiTriggerWiringModule.wifiFamiliarityMonitor(
        source = WifiLinkSource { links },
        store = store,
        salt = SaltProvider { ByteArray(SALT_BYTES) { it.toByte() } },
        clock = FixedClock,
        scope = backgroundScope,
    )

    @Test
    fun `both triggers join the set with their own IDs and the Wi-Fi kind`() = runTest {
        val monitor = monitor()
        val triggers = listOf(
            WifiTriggerWiringModule.wifiTrustedTrigger(monitor),
            WifiTriggerWiringModule.wifiUntrustedTrigger(monitor),
        )

        assertThat(triggers.map { it.meta.id })
            .containsExactly(WifiTrustedTrigger.ID, WifiUntrustedTrigger.ID).inOrder()
        assertThat(triggers.map { it.kind }.toSet()).containsExactly(TriggerKind.WIFI)
    }

    @Test
    fun `with Wi-Fi off neither trigger is active, on a new network only the untrusted one is`() = runTest {
        val monitor = monitor()
        val trusted = WifiTriggerWiringModule.wifiTrustedTrigger(monitor)
        val untrusted = WifiTriggerWiringModule.wifiUntrustedTrigger(monitor)

        assertThat(trusted.states().first().active).isFalse()
        assertThat(untrusted.states().first().active).isFalse()

        links.value = WifiLink.Connected(bssid = "02:11:22:33:44:55", ssid = "TestHome")
        assertThat(untrusted.states().first { it.active }.active).isTrue()
        assertThat(trusted.states().first().active).isFalse()
    }

    @Test
    fun `the store gets hashes, never the BSSID or the SSID`() = runTest {
        val monitor = monitor()
        links.value = WifiLink.Connected(bssid = "02:11:22:33:44:55", ssid = "TestHome")

        WifiTriggerWiringModule.wifiUntrustedTrigger(monitor).states().first { it.active }

        val record = store.records.values.single()
        assertThat(record.bssidHash).doesNotContain("02:11:22:33:44:55")
        assertThat(record.ssidHash).doesNotContain("TestHome")
        assertThat(record.bssidHash).matches("[0-9a-f]+")
    }

    private object FixedClock : Clock {
        override fun elapsedNs(): Long = 0L

        override fun wallMs(): Long = BASE_WALL_MS
    }

    private class MemoryWifiStore : WifiFamiliarStore {
        val records = LinkedHashMap<String, WifiFamiliarRecord>()
        private val days = HashMap<String, MutableSet<Long>>()

        override suspend fun get(bssidHash: String): WifiFamiliarRecord? = records[bssidHash]

        override suspend fun markDay(bssidHash: String, ssidHash: String, day: Long): WifiFamiliarRecord {
            val seen = days.getOrPut(bssidHash) { HashSet() }
            seen += day
            val old = records[bssidHash]
            val next = WifiFamiliarRecord(
                bssidHash = bssidHash,
                ssidHash = ssidHash,
                daysSeen = seen.size,
                firstDay = minOf(old?.firstDay ?: day, day),
                lastDay = maxOf(old?.lastDay ?: day, day),
            )
            records[bssidHash] = next
            return next
        }

        override suspend fun purgeUnseenSince(day: Long): Int {
            val doomed = records.values.filter { it.lastDay < day }.map { it.bssidHash }
            doomed.forEach {
                records.remove(it)
                days.remove(it)
            }
            return doomed.size
        }
    }

    private companion object {
        const val SALT_BYTES = 32
        const val BASE_WALL_MS = 1_800_000_000_000L
    }
}
