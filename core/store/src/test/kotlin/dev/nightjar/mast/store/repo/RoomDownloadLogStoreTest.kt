package dev.nightjar.mast.store.repo

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomDownloadLogStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomDownloadLogStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomDownloadLogStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun entry(tsMs: Long, blockedReason: String? = null) = DownloadLogEntry(
        tsMs = tsMs,
        jobId = "job-$tsMs",
        purpose = "tiles",
        host = "tiles.example.org",
        path = "/v1/region?key=•••",
        bytesIn = 1_024L,
        status = if (blockedReason == null) 200 else null,
        durationMs = if (blockedReason == null) 350L else null,
        regionBox = "77.0,12.0,78.0,13.0",
        blockedReason = blockedReason,
    )

    @Test
    fun `append gives a new ID and observe reads every field back`() = runTest {
        val sent = entry(1_000L)
        val blocked = entry(2_000L, blockedReason = "host_not_allowed")

        val sentId = store.append(sent.copy(id = 99L))
        val blockedId = store.append(blocked)

        assertThat(sentId).isNotEqualTo(blockedId)
        val list = store.observe(10).first()
        assertThat(list).containsExactly(blocked.copy(id = blockedId), sent.copy(id = sentId)).inOrder()
        assertThat(list.first().blocked).isTrue()
    }

    @Test
    fun `observe emits the current list, then every change, at most limit entries newest first`() = runTest {
        store.append(entry(1_000L))
        val newerId = store.append(entry(3_000L))

        store.observe(2).test {
            assertThat(awaitItem().map { it.tsMs }).containsExactly(3_000L, 1_000L).inOrder()

            val newestId = store.append(entry(5_000L))

            assertThat(awaitItem().map { it.id }).containsExactly(newestId, newerId).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `entries with the same time come newest ID first`() = runTest {
        val a = store.append(entry(1_000L))
        val b = store.append(entry(1_000L))

        assertThat(store.observe(5).first().map { it.id }).containsExactly(b, a).inOrder()
    }

    @Test
    fun `observe refuses a limit below 1`() {
        assertFailsWith<IllegalArgumentException> { store.observe(0) }
        assertFailsWith<IllegalArgumentException> { store.observe(-3) }
    }

    @Test
    fun `purgeBefore removes only older entries and counts them`() = runTest {
        store.append(entry(1_000L))
        store.append(entry(1_999L))
        store.append(entry(2_000L))
        store.append(entry(3_000L))

        assertThat(store.purgeBefore(2_000L)).isEqualTo(2)

        assertThat(store.observe(10).first().map { it.tsMs }).containsExactly(3_000L, 2_000L).inOrder()
        assertThat(store.purgeBefore(2_000L)).isEqualTo(0)
    }

    @Test
    fun `purgeBefore updates an open observer`() = runTest {
        store.append(entry(1_000L))
        store.append(entry(4_000L))

        store.observe(10).test {
            assertThat(awaitItem()).hasSize(2)

            store.purgeBefore(2_000L)

            assertThat(awaitItem().map { it.tsMs }).containsExactly(4_000L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a corrupt row is left out and the other entries still show`() = runTest {
        store.append(entry(1_000L))
        db.downloadLogDao().insert(
            DownloadRow(tsMs = 2_000L, jobId = "bad", purpose = "tiles", host = "", path = "/", bytesIn = 0L),
        )

        assertThat(store.observe(10).first().map { it.tsMs }).containsExactly(1_000L)
    }
}
