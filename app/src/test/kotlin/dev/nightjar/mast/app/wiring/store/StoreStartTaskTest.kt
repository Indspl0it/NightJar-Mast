package dev.nightjar.mast.app.wiring.store

import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.StartupLog
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StoreStartTaskTest {
    private val calls = mutableListOf<String>()
    private val failures = mutableListOf<String>()
    private val log = StartupLog { step, _ -> failures += step }

    @Test
    fun aPendingRecoveryRunsFirstThenTheWipeResumeThenTheWatcher() {
        StoreStartTask(
            recoverPending = { calls += "recover"; true },
            resumeWipe = { calls += "wipe"; null },
            startWatcher = { calls += "watcher" },
            log = log,
        ).start()

        assertEquals(listOf("recover", "wipe", "watcher"), calls)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun aFailingStepIsLoggedAndTheWatcherStillStarts() {
        StoreStartTask(
            recoverPending = { throw IllegalStateException("database key not available") },
            resumeWipe = { throw IllegalStateException("store failed") },
            startWatcher = { calls += "watcher" },
            log = log,
        ).start()

        assertEquals(listOf("watcher"), calls)
        assertEquals(listOf(StoreStartTask.PENDING_RECOVERY, StoreStartTask.WIPE_RESUME), failures)
    }

    @Test
    fun aFailingWatcherStartIsLogged() {
        StoreStartTask({ null }, { null }, { throw IllegalStateException("no graph") }, log).start()
        assertEquals(listOf(StoreStartTask.WATCHER), failures)
    }

    @Test
    fun theRetentionTaskQueuesTheDailyRunAtEachStart() {
        var queued = 0
        val task = RetentionScheduleTask { queued++ }
        task.start()
        assertEquals(1, queued)
        assertEquals("retention_schedule", task.name)
        assertEquals(AppStartOrder.DEFAULT, task.order)
    }

    @Test
    fun theStoreStartsBeforeEveryOtherOrderedTask() {
        assertTrue(AppStartOrder.STORE < AppStartOrder.CAPABILITY_WIRING)
        assertTrue(AppStartOrder.STORE < AppStartOrder.JOURNAL_RESOLVER)
        assertTrue(AppStartOrder.STORE < AppStartOrder.RECORDER)
    }
}
