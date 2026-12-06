package dev.nightjar.mast.store.repo

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract of the core:api fake tower state store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomTowerStateStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomTowerStateStore

    private val keyA = CellKey.global("lte", "001", "01", 1, 100)
    private val keyB = CellKey.global("lte", "001", "01", 1, 200)
    private val gps = AreaKey.gps(42.605, -5.603)
    private val tower = AreaKey.tower("001-01", 7L)

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomTowerStateStore(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun theAppMarkIsStoredWithItsAreaAndTime() = runTest {
        assertTrue(store.markUntrustedByApp(keyA, gps, 1_000L))
        val mark = store.mark(keyA)
        assertEquals(TowerState.UNTRUSTED, mark?.state)
        assertEquals(TowerStateSetter.APP, mark?.setBy)
        assertEquals(gps, mark?.areaKey)
        assertEquals(1_000L, mark?.setAtMs)
    }

    @Test
    fun aMarkWithoutAnAreaIsStored() = runTest {
        assertTrue(store.markUntrustedByApp(keyA, null, 5L))
        assertNull(store.mark(keyA)?.areaKey)
    }

    @Test
    fun theFirstMarkStaysWhenASecondComes() = runTest {
        assertTrue(store.markUntrustedByApp(keyA, gps, 1_000L))
        assertFalse(store.markUntrustedByApp(keyA, tower, 2_000L))
        val mark = store.mark(keyA)
        assertEquals(gps, mark?.areaKey)
        assertEquals(1_000L, mark?.setAtMs)
    }

    @Test
    fun aKeyThatIsNotACellKeyIsRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { store.markUntrustedByApp("nope", gps, 1L) }
        assertFailsWith<IllegalArgumentException> { store.recordUserDecision("nope", 1L) }
    }

    @Test
    fun theUserDecisionRowReplacesTheAppMarkAndKeepsItsTime() = runTest {
        assertTrue(store.markUntrustedByApp(keyA, gps, 1_000L))
        store.recordUserDecision(keyA, 5_000L)
        val row = store.mark(keyA)
        assertEquals(TowerState.KNOWN, row?.state)
        assertEquals(TowerStateSetter.USER, row?.setBy)
        assertNull(row?.areaKey)
        assertEquals(5_000L, row?.setAtMs)
    }

    @Test
    fun theUserDecisionRowIsStoredForATowerWithNoMark() = runTest {
        store.recordUserDecision(keyB, 7L)
        assertEquals(TowerStateSetter.USER, store.mark(keyB)?.setBy)
        assertEquals(listOf(keyB), store.allMarks().map { it.cellKey })
    }

    @Test
    fun anAppMarkFromNewerEvidenceReplacesTheUserDecisionRowOnce() = runTest {
        store.recordUserDecision(keyA, 5_000L)
        assertTrue(store.markUntrustedByApp(keyA, gps, 9_000L))
        val mark = store.mark(keyA)
        assertEquals(TowerState.UNTRUSTED, mark?.state)
        assertEquals(TowerStateSetter.APP, mark?.setBy)
        assertEquals(gps, mark?.areaKey)
        assertEquals(9_000L, mark?.setAtMs)
        // The app mark that replaced the decision row stays like any other app mark.
        assertFalse(store.markUntrustedByApp(keyA, tower, 12_000L))
        assertEquals(9_000L, store.mark(keyA)?.setAtMs)
    }

    @Test
    fun marksReadsOnlyTheNamedTowers() = runTest {
        store.markUntrustedByApp(keyA, gps, 1L)
        store.markUntrustedByApp(keyB, tower, 2L)
        assertEquals(setOf(keyA), store.marks(listOf(keyA, keyA, "lte:001-01:9:9")).keys)
        assertEquals(emptyMap(), store.marks(emptyList()))
    }

    @Test
    fun allMarksAreNewestFirst() = runTest {
        store.markUntrustedByApp(keyA, gps, 1L)
        store.markUntrustedByApp(keyB, tower, 2L)
        assertEquals(listOf(keyB, keyA), store.allMarks().map { it.cellKey })
    }

    @Test
    fun onlyRemoveDeletesAMarkAndItReportsWhetherOneWasThere() = runTest {
        store.markUntrustedByApp(keyA, gps, 1L)
        assertTrue(store.remove(keyA))
        assertFalse(store.remove(keyA))
        assertNull(store.mark(keyA))
        // After a user removal the app can mark the tower again from new evidence.
        assertTrue(store.markUntrustedByApp(keyA, tower, 9L))
    }

    @Test
    fun aRowThatIsNotValidIsLeftOutOfEveryRead() = runTest {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO tower_states (cell_key, state, set_by, area_key, set_ms) VALUES ('$keyA', 'bogus', 'app', NULL, 1)",
        )
        assertNull(store.mark(keyA))
        assertEquals(emptyList(), store.allMarks())
        assertEquals(emptyMap(), store.marks(listOf(keyA)))
    }

    @Test
    fun anAreaTextThatDoesNotParseGivesAMarkWithoutAnArea() = runTest {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO tower_states (cell_key, state, set_by, area_key, set_ms) " +
                "VALUES ('$keyA', 'untrusted', 'app', 'moon:base', 1)",
        )
        val mark = store.mark(keyA)
        assertEquals(TowerState.UNTRUSTED, mark?.state)
        assertNull(mark?.areaKey)
    }

    @Test
    fun observeEmitsTheMarksAndEachChange() = runTest {
        store.observeMarks().test {
            assertEquals(emptyList(), awaitItem())
            store.markUntrustedByApp(keyA, gps, 1L)
            assertEquals(listOf(keyA), awaitItem().map { it.cellKey })
            store.remove(keyA)
            assertEquals(emptyList(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }
}
