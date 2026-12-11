package dev.nightjar.mast.recorder.location

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

/** Location fixes: providers, permission and toggle gates, the passive request and the one-shot fix. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationSamplerTest {

    private val writer = FakeWriter()
    private val source = FakeSource()
    private val permission = FakePermission(granted = true)
    private val prefs = FakePrefs()
    private val sampler = LocationSampler(source, permission, prefs, writer)

    // Providers.

    @Test
    fun `the recording runs only a passive request and never a continuous satellite request`() = runTest {
        val job = launch { sampler.run() }
        runCurrent()
        sampler.requestFix()
        prefs.useLocation.value = false
        runCurrent()
        prefs.useLocation.value = true
        runCurrent()
        permission.set(false)
        runCurrent()
        permission.set(true)
        runCurrent()
        job.cancel()
        assertThat(source.requests.map { it.first }.toSet()).containsExactly(FixProvider.PASSIVE)
        assertThat(source.oneShots).isEqualTo(1)
    }

    @Test
    fun `the location code names no network or fused provider`() {
        val dir = listOf(
            File("src/main/kotlin/dev/nightjar/mast/recorder/location"),
            File("core/recorder/src/main/kotlin/dev/nightjar/mast/recorder/location"),
        ).firstOrNull { it.isDirectory } ?: error("The location sources are not found from ${File(".").absolutePath}")
        val banned = listOf("NETWORK_PROVIDER", "FUSED_PROVIDER", "\"network\"", "\"fused\"", "com.google.android.gms", "getLastKnownLocation")
        val sources = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertThat(sources).isNotEmpty()
        sources.forEach { file ->
            val text = file.readText()
            banned.forEach { word -> assertThat(text).doesNotContain(word) }
        }
    }

    @Test
    fun `passive fixes from other providers, mock fixes and invalid positions are discarded`() = runTest {
        sampler.onFix(fix(0, provider = "network"), FixProvider.PASSIVE)
        sampler.onFix(fix(0, provider = "fused"), FixProvider.PASSIVE)
        sampler.onFix(fix(0, mock = true), FixProvider.GPS)
        sampler.onFix(fix(0, lat = Double.NaN), FixProvider.GPS)
        sampler.onFix(fix(0, lat = 91.0), FixProvider.GPS)
        sampler.onFix(fix(0, lat = 0.0, lon = 0.0), FixProvider.GPS)
        assertThat(rows()).isEmpty()
        assertThat(sampler.discarded).isEqualTo(6)
        sampler.onFix(fix(0), FixProvider.PASSIVE)
        assertThat(rows().single().provider).isEqualTo("passive")
    }

    // Gates.

    @Test
    fun `without permission there is no request and no row`() = runTest {
        permission.granted = false
        val job = launch { sampler.run() }
        // No timer asks for the permission again.
        advanceTimeBy(3_600_000)
        assertThat(source.requests).isEmpty()
        assertThat(rows()).isEmpty()
        assertThat(sampler.requestFix()).isFalse()
        assertThat(source.oneShots).isEqualTo(0)
        permission.set(true)
        runCurrent()
        assertThat(source.requests).isNotEmpty()
        job.cancel()
    }

    @Test
    fun `a permission check that fails counts as no permission`() = runTest {
        permission.fail = true
        val job = launch { sampler.run() }
        advanceTimeBy(60_000)
        assertThat(source.requests).isEmpty()
        job.cancel()
    }

    @Test
    fun `the Use location toggle starts and stops the request and blocks the one-shot fix`() = runTest {
        prefs.useLocation.value = false
        val job = launch { sampler.run() }
        runCurrent()
        assertThat(source.requests).isEmpty()
        assertThat(sampler.requestFix()).isFalse()
        assertThat(source.oneShots).isEqualTo(0)
        prefs.useLocation.value = true
        runCurrent()
        assertThat(source.active).containsExactly(FixProvider.PASSIVE)
        prefs.useLocation.value = false
        runCurrent()
        assertThat(source.active).isEmpty()
        job.cancel()
    }

    @Test
    fun `a security error stops the request and the sampler asks again when the permission changes`() = runTest {
        source.throwSecurity = true
        val job = launch { sampler.run() }
        runCurrent()
        assertThat(sampler.securityErrors).isEqualTo(1)
        source.throwSecurity = false
        advanceTimeBy(3_600_000)
        assertThat(source.active).isEmpty()
        permission.changed.emit(Unit)
        runCurrent()
        assertThat(source.active).containsExactly(FixProvider.PASSIVE)
        job.cancel()
    }

    // The one-shot fix.

    @Test
    fun `one request makes one satellite request and one row`() = runTest {
        source.next = fix(0)

        assertThat(sampler.requestFix()).isTrue()

        assertThat(source.oneShots).isEqualTo(1)
        assertThat(source.lastTimeoutMs).isEqualTo(LocationSampler.ONE_FIX_TIMEOUT_MS)
        assertThat(rows().single().provider).isEqualTo("gps")
    }

    @Test
    fun `no fix in time writes no row`() = runTest {
        source.next = null

        assertThat(sampler.requestFix()).isFalse()
        assertThat(rows()).isEmpty()
    }

    @Test
    fun `a refused one-shot request is counted and writes no row`() = runTest {
        source.throwSecurity = true

        assertThat(sampler.requestFix()).isFalse()
        assertThat(sampler.securityErrors).isEqualTo(1)
        assertThat(rows()).isEmpty()
    }

    @Test
    fun `a one-shot fix is written even when it follows a passive row closely`() = runTest {
        sampler.onFix(fix(0), FixProvider.PASSIVE)
        sampler.onFix(fix(1_000), FixProvider.GPS)

        assertThat(rows().map { it.provider }).containsExactly("passive", "gps").inOrder()
    }

    // Rows.

    @Test
    fun `passive rows are spaced by the passive interval, so a navigation app does not fill the table`() = runTest {
        sampler.onFix(fix(0, speed = 3.0), FixProvider.PASSIVE)
        sampler.onFix(fix(1_000, speed = 3.0), FixProvider.PASSIVE)
        sampler.onFix(fix(26_000, speed = 3.0), FixProvider.PASSIVE)
        sampler.onFix(fix(27_000, speed = 3.0), FixProvider.PASSIVE)

        assertThat(rows().map { it.tsMs - WALL0 }).containsExactly(0L, 27_000L).inOrder()
    }

    @Test
    fun `a row is marked as moving from the ground speed of its fix`() = runTest {
        sampler.onFix(fix(0, speed = 1.0), FixProvider.PASSIVE)
        sampler.onFix(fix(60_000, speed = 0.4), FixProvider.PASSIVE)
        sampler.onFix(fix(120_000, speed = null), FixProvider.PASSIVE)

        assertThat(rows().map { it.moving }).containsExactly(true, false, false).inOrder()
    }

    @Test
    fun `a row holds the fix values and drops values that are not valid`() = runTest {
        sampler.onFix(fix(0, speed = Double.NaN, acc = -1.0), FixProvider.GPS)
        assertThat(rows().single()).isEqualTo(
            LocationFix(tsMs = WALL0, lat = LAT0, lon = LON0, accM = null, speedMps = null, provider = "gps", moving = false),
        )
    }

    @Test
    fun `a dropped row is counted`() = runTest {
        writer.accept = false
        sampler.onFix(fix(0), FixProvider.GPS)
        assertThat(sampler.dropped).isEqualTo(1)
    }

    @Test
    fun `a fix from a new boot starts the series again`() = runTest {
        sampler.onFix(fix(7_200_000, speed = 3.0), FixProvider.GPS)
        sampler.onFix(fix(1_000, speed = 0.0), FixProvider.PASSIVE)
        assertThat(rows()).hasSize(2)
        assertThat(rows().last().moving).isFalse()
    }

    // Helpers.

    private fun rows(): List<LocationFix> = writer.rows

    private fun fix(
        atMs: Long,
        provider: String = "gps",
        lat: Double = LAT0,
        lon: Double = LON0,
        acc: Double? = 5.0,
        speed: Double? = 0.0,
        mock: Boolean = false,
    ) = RawFix(provider, lat, lon, acc, speed, WALL0 + atMs, atMs * 1_000_000L, mock)

    private class FakeWriter : LocationFixWriter {
        var accept = true
        val rows = mutableListOf<LocationFix>()

        override fun offer(fix: LocationFix): Boolean = accept.also { if (it) rows += fix }
    }

    private class FakePermission(@Volatile var granted: Boolean) : LocationPermission {
        @Volatile var fail = false

        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

        /** Sets the permission and tells the readers, as the system does. */
        suspend fun set(value: Boolean) {
            granted = value
            changed.emit(Unit)
        }

        override fun changes(): Flow<Unit> = changed

        override fun granted(): Boolean {
            if (fail) throw IllegalStateException("no state")
            return granted
        }
    }

    private class FakePrefs : PreferenceStore {
        val useLocation = MutableStateFlow(true)

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: PrefKey<T>): Flow<T> {
            check(key == LocationPrefs.USE_LOCATION) { "Unexpected key $key" }
            return useLocation as Flow<T>
        }

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            useLocation.value = value as Boolean
        }
    }

    /** Records each request and lets a test send fixes to the open requests. */
    private class FakeSource : SatelliteLocationSource {
        val requests = mutableListOf<Pair<FixProvider, Long>>()
        val active = mutableListOf<FixProvider>()
        var throwSecurity = false
        var next: RawFix? = null
        var oneShots = 0
        var lastTimeoutMs: Long? = null

        override fun fixes(provider: FixProvider, intervalMs: Long): Flow<RawFix> = flow {
            if (throwSecurity) throw SecurityException("no permission")
            val channel = Channel<RawFix>(Channel.UNLIMITED)
            requests += provider to intervalMs
            active += provider
            try {
                for (fix in channel) emit(fix)
            } finally {
                active -= provider
            }
        }

        override suspend fun currentFix(timeoutMs: Long): RawFix? {
            if (throwSecurity) throw SecurityException("no permission")
            oneShots++
            lastTimeoutMs = timeoutMs
            return next
        }
    }

    private companion object {
        const val WALL0 = 1_790_000_000_000L
        // A synthetic point in the open sea.
        const val LAT0 = 13.37
        const val LON0 = 63.41
    }
}
