package dev.nightjar.mast.policy.triggers.wifi

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.core.api.fakes.store.FakeWifiFamiliarStore
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.security.IdHasher
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WifiFamiliarityTriggerTest {
    private val clock = FakeClock(startWallMs = DAY_START_MS + 9.hours.inWholeMilliseconds)
    private val store = FakeWifiFamiliarStore()
    private val hasher = IdHasher(SaltProvider { ByteArray(SALT_BYTES) { it.toByte() } })
    private val links = MutableStateFlow<WifiLink>(WifiLink.Disconnected)

    private fun TestScope.monitor(
        source: WifiLinkSource = WifiLinkSource { links },
        familiarStore: WifiFamiliarStore = store,
    ) = WifiFamiliarityMonitor(
        source = source,
        store = familiarStore,
        hasher = hasher,
        clock = clock,
        scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        zone = { ZoneOffset.UTC },
    )

    private val home = WifiLink.Connected(bssid = "02:11:22:33:44:55", ssid = "TestHome")
    private val cafe = WifiLink.Connected(bssid = "02:66:77:88:99:aa", ssid = "TestCafe")

    @Test
    fun `a network becomes familiar on the third separate day and the trusted overlay turns on`() = runTest {
        val monitor = monitor()
        val trusted = WifiTrustedTrigger(monitor)
        val untrusted = WifiUntrustedTrigger(monitor)

        monitor.familiarity.test {
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.OFF)
            links.value = home
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.UNFAMILIAR)
            assertThat(untrusted.states().first().active).isTrue()
            assertThat(trusted.states().first().active).isFalse()

            // Day 2.
            links.value = WifiLink.Disconnected
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.OFF)
            clock.advance(1.days)
            links.value = home
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.UNFAMILIAR)

            // Day 3.
            links.value = WifiLink.Disconnected
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.OFF)
            clock.advance(1.days)
            links.value = home
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.FAMILIAR)
            assertThat(trusted.states().first().active).isTrue()
            assertThat(untrusted.states().first().active).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.get(hashOf("wifi.bssid:", home.bssid))?.daysSeen).isEqualTo(3)
    }

    @Test
    fun `more connections on one day count that day once`() = runTest {
        val monitor = monitor()
        monitor.familiarity.test {
            awaitItem()
            repeat(3) {
                links.value = home
                assertThat(awaitItem()).isEqualTo(WifiFamiliarity.UNFAMILIAR)
                links.value = WifiLink.Disconnected
                assertThat(awaitItem()).isEqualTo(WifiFamiliarity.OFF)
            }
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.get(hashOf("wifi.bssid:", home.bssid))?.daysSeen).isEqualTo(1)
    }

    @Test
    fun `with Wi-Fi off neither overlay is active`() = runTest {
        val monitor = monitor()

        assertThat(WifiTrustedTrigger(monitor).states().first().active).isFalse()
        assertThat(WifiUntrustedTrigger(monitor).states().first().active).isFalse()
    }

    @Test
    fun `a known SSID on another access point is not familiar`() = runTest {
        learn(home, days = 3)
        val monitor = monitor()
        links.value = WifiLink.Connected(bssid = "02:00:00:00:00:01", ssid = home.ssid)

        assertThat(WifiUntrustedTrigger(monitor).states().first().active).isTrue()
        assertThat(WifiTrustedTrigger(monitor).states().first().active).isFalse()
    }

    @Test
    fun `a known access point with another SSID is not familiar and its days are not counted`() = runTest {
        learn(home, days = 3)
        val monitor = monitor()
        links.value = WifiLink.Connected(bssid = home.bssid, ssid = "TestFake")

        assertThat(WifiUntrustedTrigger(monitor).states().first().active).isTrue()
        val record = store.get(hashOf("wifi.bssid:", home.bssid))
        assertThat(record?.ssidHash).isEqualTo(hashOf("wifi.ssid:", home.ssid))
        assertThat(record?.daysSeen).isEqualTo(3)
    }

    @Test
    fun `a hidden SSID or BSSID is unknown and counts as untrusted`() = runTest {
        val monitor = monitor()
        val untrusted = WifiUntrustedTrigger(monitor)

        for (hidden in listOf(WifiLink.Connected(null, "TestHome"), WifiLink.Connected(home.bssid, null))) {
            links.value = hidden
            untrusted.states().test {
                val state = awaitItem()
                assertThat(state.active).isTrue()
                assertThat(state.reasonKey).isEqualTo(WifiUntrustedTrigger.REASON_UNKNOWN)
                cancelAndIgnoreRemainingEvents()
            }
            assertThat(WifiTrustedTrigger(monitor).states().first().active).isFalse()
        }
        assertThat(store.get(hashOf("wifi.bssid:", home.bssid))).isNull()
    }

    @Test
    fun `a store failure or a source failure is unknown, never familiar`() = runTest {
        learn(home, days = 3)
        val failingStore = object : WifiFamiliarStore by store {
            override suspend fun markDay(bssidHash: String, ssidHash: String, day: Long): WifiFamiliarRecord =
                throw IOException("disk full")
        }
        links.value = home
        assertThat(monitor(familiarStore = failingStore).familiarity.first()).isEqualTo(WifiFamiliarity.UNKNOWN)

        val failingSource = WifiLinkSource { flow { throw IllegalStateException("no callback") } }
        assertThat(monitor(source = failingSource).familiarity.first()).isEqualTo(WifiFamiliarity.UNKNOWN)
    }

    @Test
    fun `the overlay follows a change of network at once, well inside 10 s`() = runTest {
        learn(home, days = 3)
        val monitor = monitor()
        val trusted = WifiTrustedTrigger(monitor)
        trusted.states().test {
            assertThat(awaitItem().active).isFalse()
            val start = currentTime
            links.value = home
            assertThat(awaitItem().active).isTrue()
            links.value = cafe
            assertThat(awaitItem().active).isFalse()
            assertThat(currentTime - start).isLessThan(10.seconds.inWholeMilliseconds)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a connection that stays up past midnight marks the new day`() = runTest {
        learn(home, days = 1)
        val monitor = monitor()
        links.value = home
        monitor.familiarity.test {
            // Yesterday and today: 2 days.
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.UNFAMILIAR)
            // The day started at 09:00 UTC: midnight is 15 h later.
            clock.advance(15.hours)
            testScheduler.advanceTimeBy(15.hours.inWholeMilliseconds + 1)
            assertThat(awaitItem()).isEqualTo(WifiFamiliarity.FAMILIAR)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the system values for a hidden network normalize to null`() {
        assertThat(WifiLink.normalizeBssid(WifiLink.HIDDEN_BSSID)).isNull()
        assertThat(WifiLink.normalizeBssid(null)).isNull()
        assertThat(WifiLink.normalizeBssid("not a bssid")).isNull()
        assertThat(WifiLink.normalizeBssid("02:AB:CD:EF:01:23")).isEqualTo("02:ab:cd:ef:01:23")
        assertThat(WifiLink.normalizeSsid(WifiLink.HIDDEN_SSID)).isNull()
        assertThat(WifiLink.normalizeSsid("\"\"")).isNull()
        assertThat(WifiLink.normalizeSsid("\"TestHome\"")).isEqualTo("TestHome")
        assertThat(WifiLink.normalizeSsid("TestHome")).isEqualTo("TestHome")
        assertThat(WifiLink.Connected("02:ab:cd:ef:01:23", "TestHome").toString()).doesNotContain("TestHome")
    }

    private suspend fun learn(link: WifiLink.Connected, days: Int) {
        val today = clock.wallMs() / DAY_MS
        repeat(days) {
            store.markDay(hashOf("wifi.bssid:", link.bssid), hashOf("wifi.ssid:", link.ssid), today - 1 - it)
        }
    }

    private fun hashOf(domain: String, value: String?): String = hasher.hashHex(domain + checkNotNull(value))

    private companion object {
        const val SALT_BYTES = 32
        const val DAY_MS = 86_400_000L
        const val DAY_START_MS = 20_000L * DAY_MS
    }
}
