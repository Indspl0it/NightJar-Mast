package dev.nightjar.mast.recorder.budget

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Fills every recorder category past its cap on a real SQLite file of the device and runs the
 * budget check once.
 *
 * For each category the test writes pinned rows first (the oldest times), then unpinned rows
 * until the category holds 120 % of its cap. After the check:
 * - the category uses at most the trim target (90 % of the cap) plus one row,
 * - every pinned row is still there, although the pinned rows are the oldest,
 * - the unpinned rows that stay are the newest ones: the newest row is kept and the kept rows
 *   form one block at the end of the time line.
 * Then it adds pinned rows until the pinned data is above 200 MB and checks that the Keep history
 * state warns, and that no pinned row was trimmed.
 *
 * Procedure: run on the reference device or an emulator with at least 1 GB of free storage:
 * `./gradlew :core:recorder:connectedDebugAndroidTest
 * -Pandroid.testInstrumentationRunnerArguments.class=dev.nightjar.mast.recorder.budget.StorageFillTest`.
 * The test writes its result to `<external files>/budget/fill.json` and logs the path with the
 * tag `NightJarBudget`. Copy the verdict into `budget-baseline.json`. The test changes no setting
 * and touches no app data; it deletes its own database file at the end.
 */
@RunWith(AndroidJUnit4::class)
class StorageFillTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var file: File
    private lateinit var storage: SqliteRecorderStorage

    @Before
    fun open() {
        file = File(context.cacheDir, "budget-fill-test.db")
        SqliteRecorderStorageFiles.deleteLeftovers(file)
        storage = SqliteRecorderStorage(file)
    }

    @After
    fun close() {
        storage.close()
    }

    @Test
    fun eachCategoryTrimsOldestUnpinnedRowsAndKeepsPinnedRows() = runBlocking {
        val budget = RecorderBudget(storage.port, DefaultPreferences, DeviceClock)
        val results = JSONArray()
        var firstTsMs = START_TS_MS
        val filled = ArrayList<Filled>()
        for (category in RecorderCategory.entries) {
            val fill = fillCategory(category, firstTsMs)
            filled += fill
            firstTsMs = fill.nextTsMs
        }

        budget.check()

        for (fill in filled) {
            val category = fill.category
            val usage = storage.port.usage(category.tables)
            val pinned = storage.rows(category.tables, pinned = true)
            val unpinned = storage.rows(category.tables, pinned = false)
            val target = category.capBytes / PERCENT * RecorderBudget.TRIM_TARGET_PERCENT

            assertTrue(
                "${category.key}: ${usage.bytes} bytes after the check, target $target",
                usage.bytes <= target + fill.rowBytes,
            )
            assertEquals("${category.key}: pinned rows lost", fill.pinnedRows, pinned.count)
            assertEquals("${category.key}: oldest pinned row lost", fill.firstPinnedTsMs, pinned.minTsMs)
            assertTrue("${category.key}: every unpinned row was deleted", unpinned.count > 0L)
            assertEquals("${category.key}: newest unpinned row lost", fill.lastUnpinnedTsMs, unpinned.maxTsMs)
            val keptFrom = unpinned.minTsMs ?: error("${category.key}: no unpinned row")
            assertEquals(
                "${category.key}: kept unpinned rows are not the newest block",
                fill.lastUnpinnedTsMs - keptFrom + 1,
                unpinned.count,
            )
            results.put(
                JSONObject()
                    .put("category", category.key)
                    .put("cap_bytes", category.capBytes)
                    .put("filled_bytes", fill.filledBytes)
                    .put("after_check_bytes", usage.bytes)
                    .put("pinned_bytes", fill.pinnedRows * fill.rowBytes)
                    .put("pinned_rows_kept", pinned.count),
            )
        }
        assertEquals("storage reads or deletes failed", 0L, budget.failures)

        // Pinned data: the budget reads it, and the Health warning starts above 200 MB.
        val pinnedNow = storage.pinnedBytes()
        assertEquals("pinned size in the Keep history state", pinnedNow, budget.state.value.pinnedBytes)
        assertTrue("no warning at $pinnedNow pinned bytes", !budget.state.value.pinnedOverLimit)
        val rowBytes = ROW_PAYLOAD_BYTES + SqliteRecorderStorage.ROW_OVERHEAD_BYTES
        val extraRows = (RecorderBudget.PINNED_WARNING_BYTES - pinnedNow) / rowBytes + 1
        storage.fill("events", extraRows.toInt(), ROW_PAYLOAD_BYTES.toInt(), firstTsMs, pinned = true)
        budget.check()
        assertTrue("pinned data above 200 MB must warn", budget.state.value.pinnedOverLimit)
        assertEquals("pinned rows were trimmed", storage.pinnedBytes(), budget.state.value.pinnedBytes)

        BudgetBaseline.writeReport(
            context,
            "fill",
            JSONObject()
                .put("verdict", "met")
                .put("pinned_warning_above_bytes", RecorderBudget.PINNED_WARNING_BYTES)
                .put("measured_on", System.currentTimeMillis())
                .put("categories", results),
        )
        Unit
    }

    /** Writes the pinned rows of [category], then unpinned rows up to 120 % of its cap. */
    private fun fillCategory(category: RecorderCategory, firstTsMs: Long): Filled {
        val rowBytes = ROW_PAYLOAD_BYTES + SqliteRecorderStorage.ROW_OVERHEAD_BYTES
        val pinnedRows = (category.capBytes / PINNED_SHARE_DIVISOR / rowBytes).coerceAtLeast(1L)
        val totalRows = category.capBytes / PERCENT * FILL_PERCENT / rowBytes + 1
        val unpinnedRows = totalRows - pinnedRows
        val tables = category.tables
        val pinnedFirst = firstTsMs

        // Pinned rows go to the first table, and unpinned rows are spread over all tables in
        // turn, so the oldest-first order must cross tables.
        storage.fill(tables.first(), pinnedRows.toInt(), ROW_PAYLOAD_BYTES.toInt(), pinnedFirst, pinned = true)
        var ts = pinnedFirst + pinnedRows
        var left = unpinnedRows
        var index = 0
        while (left > 0) {
            val count = minOf(left, CHUNK_ROWS)
            storage.fill(tables[index % tables.size], count.toInt(), ROW_PAYLOAD_BYTES.toInt(), ts, pinned = false)
            ts += count
            left -= count
            index++
        }
        return Filled(
            category = category,
            rowBytes = rowBytes,
            pinnedRows = pinnedRows,
            firstPinnedTsMs = pinnedFirst,
            lastUnpinnedTsMs = ts - 1,
            filledBytes = totalRows * rowBytes,
            nextTsMs = ts + GAP_MS,
        )
    }

    private data class Filled(
        val category: RecorderCategory,
        val rowBytes: Long,
        val pinnedRows: Long,
        val firstPinnedTsMs: Long,
        val lastUnpinnedTsMs: Long,
        val filledBytes: Long,
        val nextTsMs: Long,
    )

    /** Every setting at its default. */
    private object DefaultPreferences : PreferenceStore {
        override fun <T> get(key: PrefKey<T>): Flow<T> = flowOf(key.read(null))

        override suspend fun <T> set(key: PrefKey<T>, value: T) = Unit
    }

    private object DeviceClock : Clock {
        override fun elapsedNs(): Long = SystemClock.elapsedRealtimeNanos()

        override fun wallMs(): Long = System.currentTimeMillis()
    }

    private companion object {
        const val START_TS_MS: Long = 1_700_000_000_000L
        const val ROW_PAYLOAD_BYTES: Long = 64L * 1024
        const val CHUNK_ROWS: Long = 200L
        const val GAP_MS: Long = 1_000L
        const val PERCENT: Long = 100L
        const val FILL_PERCENT: Long = 120L

        /** Pinned rows hold one tenth of the cap. */
        const val PINNED_SHARE_DIVISOR: Long = 10L
    }
}

/** Removes a database file and its journal files that an earlier run left. */
internal object SqliteRecorderStorageFiles {
    fun deleteLeftovers(file: File) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            val leftover = File(file.path + suffix)
            if (leftover.exists()) leftover.delete()
        }
    }
}
