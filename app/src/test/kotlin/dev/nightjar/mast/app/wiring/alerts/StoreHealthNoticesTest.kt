package dev.nightjar.mast.app.wiring.alerts

import dev.nightjar.mast.alerts.system.SystemNotice
import dev.nightjar.mast.store.api.StoreHealth.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class StoreHealthNoticesTest {

    @Test
    fun aCorruptStoreShowsTheNoticeAndAnOpenStoreRemovesIt() = runTest {
        val states = MutableStateFlow(State.OPEN)
        val posted = mutableListOf<SystemNotice>()
        var cancels = 0
        StoreHealthNotices(states, { posted += it }, { cancels++ }).start(backgroundScope)
        runCurrent()
        assertEquals(0, cancels, "No notice was shown, so nothing is removed at start")

        states.value = State.CORRUPT
        runCurrent()
        states.value = State.RECOVERING
        runCurrent()
        assertEquals(listOf<SystemNotice>(SystemNotice.HealthDegraded(StoreHealthNotices.REASON_STORE)), posted)
        assertEquals(0, cancels)

        states.value = State.OPEN
        runCurrent()
        assertEquals(1, cancels)
    }

    @Test
    fun aLostStoreKeyShowsTheStartFreshNotice() = runTest {
        val states = MutableStateFlow(State.OPEN)
        val lost = MutableStateFlow(false)
        val posted = mutableListOf<SystemNotice>()
        var cancels = 0
        StoreHealthNotices(states, { posted += it }, { cancels++ }, lost).start(backgroundScope)
        runCurrent()

        lost.value = true
        states.value = State.CORRUPT
        runCurrent()
        assertEquals(SystemNotice.HealthDegraded(SystemNotice.HealthDegraded.REASON_STORE_KEY_LOST), posted.last())

        lost.value = false
        states.value = State.OPEN
        runCurrent()
        assertEquals(1, cancels)
    }

    @Test
    fun aHealthyOrRetryingStoreNeverShowsANotice() = runTest {
        val states = MutableStateFlow(State.OPEN)
        val lost = MutableStateFlow(false)
        val posted = mutableListOf<SystemNotice>()
        var cancels = 0
        StoreHealthNotices(states, { posted += it }, { cancels++ }, lost).start(backgroundScope)
        runCurrent()

        states.value = State.RECOVERING
        runCurrent()
        states.value = State.OPEN
        runCurrent()
        // A key-lost flag without a store that fails to open is no proof of a fault.
        lost.value = true
        runCurrent()

        assertEquals(emptyList<SystemNotice>(), posted, "Only a store that fails to open is a fault")
        assertEquals(0, cancels)
    }

    @Test
    fun theNoticeStartsOnce() = runTest {
        val notices = StoreHealthNotices(MutableStateFlow(State.OPEN), {}, {})
        notices.start(backgroundScope)
        assertNull(notices.start(backgroundScope))
    }
}
