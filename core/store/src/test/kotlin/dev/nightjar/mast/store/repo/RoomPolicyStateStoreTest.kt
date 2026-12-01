package dev.nightjar.mast.store.repo

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.PolicyStateRow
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
import kotlin.test.assertNull

/** The contract of the core:api fake policy state store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomPolicyStateStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomPolicyStateStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomPolicyStateStore(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun everyLockdownKindRoundTrips() = runTest {
        val states = listOf(
            PolicyState(SimSlot.DEVICE, Level.WATCH, lockdown = null, updatedMs = 1L),
            PolicyState(SimSlot(0), Level.GUARD, ActiveLockdown.oneHour(startedMs = 100L), updatedMs = 2L),
            PolicyState(SimSlot(1), Level.GUARD, ActiveLockdown(LockdownEnd.HERE, 200L, placeKey = "place-7"), 3L),
            PolicyState(SimSlot(2), Level.LOCKDOWN, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, 300L), 4L),
        )

        states.forEach { store.put(it) }

        states.forEach { assertEquals(it, store.get(it.sim)) }
        assertNull(store.get(SimSlot(5)))
    }

    @Test
    fun putReplacesTheStateOfItsSim() = runTest {
        store.put(PolicyState(SimSlot(0), Level.WATCH, updatedMs = 1L))
        val next = PolicyState(SimSlot(0), Level.GUARD, updatedMs = 2L)

        store.put(next)

        assertEquals(next, store.get(SimSlot(0)))
    }

    @Test
    fun observeListsBySlotAndEmitsEachChange() = runTest {
        store.put(PolicyState(SimSlot(1), Level.WATCH, updatedMs = 1L))

        store.observe().test {
            assertEquals(listOf(SimSlot(1)), awaitItem().map { it.sim })
            store.put(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 2L))
            assertEquals(listOf(SimSlot.DEVICE, SimSlot(1)), awaitItem().map { it.sim })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aBrokenActiveLockdownComesBackUntilStopped() = runTest {
        db.policyDao().upsertState(
            PolicyStateRow(
                simId = 0,
                level = "guard",
                lockdownActive = true,
                lockdownEndKind = "bogus",
                updatedMs = 9L,
            ),
        )
        db.policyDao().upsertState(
            PolicyStateRow(
                simId = 1,
                level = "guard",
                lockdownActive = true,
                lockdownEndKind = "one_hour",
                lockdownEndValue = "not-a-number",
                lockdownStartedMs = 50L,
                updatedMs = 9L,
            ),
        )

        assertEquals(ActiveLockdown(LockdownEnd.UNTIL_STOPPED, 9L), store.get(SimSlot(0))?.lockdown)
        assertEquals(ActiveLockdown.oneHour(50L), store.get(SimSlot(1))?.lockdown)
    }

    @Test
    fun anUnknownLevelReadsAsNoState() = runTest {
        db.policyDao().upsertState(PolicyStateRow(simId = 0, level = "panic", updatedMs = 1L))

        assertNull(store.get(SimSlot(0)))
    }

    @Test
    fun replaceDesiredReplacesEverySimAndRefusesDuplicates() = runTest {
        val a = DesiredStateEntry(SimSlot(0), "block_2g", "on", "preset", 1L)
        val b = DesiredStateEntry(SimSlot.DEVICE, "lockdown", "off", "safety", 2L)
        val c = DesiredStateEntry(SimSlot(1), "block_2g", "off", "override", 3L)
        store.replaceDesired(listOf(a, c))

        store.replaceDesired(listOf(a, b))
        assertEquals(listOf(b, a), store.desired())

        assertFailsWith<IllegalArgumentException> { store.replaceDesired(listOf(c, c.copy(value = "on"))) }
        assertEquals(listOf(b, a), store.desired())

        store.replaceDesired(emptyList())
        assertEquals(emptyList(), store.desired())
    }
}
