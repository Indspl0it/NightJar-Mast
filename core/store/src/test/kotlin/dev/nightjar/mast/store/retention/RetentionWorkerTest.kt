package dev.nightjar.mast.store.retention

import android.content.Context
import android.database.SQLException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.DAY
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.NOW
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RetentionWorkerTest {

    private lateinit var context: Context
    private lateinit var room: NightJarDatabase
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var fx: RetentionFixture
    private lateinit var slicesDir: File
    private val clock = FakeRetentionClock(NOW)

    private val events7 = RetentionRule("events", "ts_ms", 7.days, pinAware = true)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        room = NightJarDatabase.buildInMemory(context)
        db = room.openHelper.writableDatabase
        fx = RetentionFixture(db)
        slicesDir = Files.createTempDirectory("slices").toFile()
    }

    @After
    fun tearDown() {
        room.close()
        slicesDir.listFiles()?.forEach { it.delete() }
        slicesDir.delete()
    }

    private fun TestScope.executor(
        database: () -> SupportSQLiteDatabase = { db },
        budget: StorageBudget? = null,
    ) = RetentionExecutor(
        database = database,
        slicesDir = slicesDir,
        clock = clock,
        holds = RetentionHolds(),
        budget = budget,
        dispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    private fun factory(executor: RetentionExecutor, rules: Set<RetentionRule>) = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker = RetentionWorker(appContext, workerParameters, executor, rules)
    }

    private fun worker(executor: RetentionExecutor, rules: Set<RetentionRule> = setOf(events7), attempt: Int = 0) =
        TestListenableWorkerBuilder<RetentionWorker>(context)
            .setWorkerFactory(factory(executor, rules))
            .setRunAttemptCount(attempt)
            .build()

    @Test
    fun completedRunIsASuccessWithItsCounts() = runTest {
        val old = fx.event(NOW - 8 * DAY)
        val recent = fx.event(NOW - DAY)
        val result = worker(executor()).doWork()
        val success = assertIs<ListenableWorker.Result.Success>(result)
        assertEquals(RetentionOutcome.COMPLETED.name, success.outputData.getString(RetentionWorker.KEY_OUTCOME))
        assertEquals(1L, success.outputData.getLong(RetentionWorker.KEY_DELETED_ROWS, -1))
        assertFalse(fx.exists("events", old))
        assertTrue(fx.exists("events", recent))
    }

    @Test
    fun emptyRuleSetIsASuccessThatDeletesNothing() = runTest {
        val old = fx.event(NOW - 800 * DAY)
        val result = worker(executor(), rules = emptySet()).doWork()
        val success = assertIs<ListenableWorker.Result.Success>(result)
        assertEquals(0L, success.outputData.getLong(RetentionWorker.KEY_DELETED_ROWS, -1))
        assertTrue(fx.exists("events", old))
    }

    @Test
    fun invalidClockFailsThePeriodAndDeletesNothing() = runTest {
        val event = fx.event(0)
        clock.wall = -1
        val failure = assertIs<ListenableWorker.Result.Failure>(worker(executor()).doWork())
        assertEquals(RetentionOutcome.CLOCK_INVALID.name, failure.outputData.getString(RetentionWorker.KEY_OUTCOME))
        assertTrue(fx.exists("events", event))
    }

    @Test
    fun errorFromTheDatabaseFailsThePeriodAndIsNeverThrown() = runTest {
        val broken = executor(database = { throw SQLException("database closed") })
        val failure = assertIs<ListenableWorker.Result.Failure>(worker(broken).doWork())
        assertEquals(RetentionWorker.OUTCOME_ERROR, failure.outputData.getString(RetentionWorker.KEY_OUTCOME))
        assertEquals("database closed", failure.outputData.getString(RetentionWorker.KEY_ERROR))
    }

    @Test
    fun longErrorMessageIsCut() = runTest {
        val broken = executor(database = { throw SQLException("x".repeat(1_000)) })
        val failure = assertIs<ListenableWorker.Result.Failure>(worker(broken).doWork())
        assertEquals(RetentionWorker.MAX_ERROR_CHARS, failure.outputData.getString(RetentionWorker.KEY_ERROR)?.length)
    }

    @Test
    fun runThatFindsAnotherRunInProgressIsASuccess() = runTest {
        fx.event(NOW - 8 * DAY)
        val gate = CompletableDeferred<Unit>()
        // The budget suspends the first run inside the trim, so the run lock stays held.
        val executor = executor(budget = object : StorageBudget {
            override suspend fun usedBytes(): Long? {
                gate.await()
                return 0
            }
        })
        val first = async { executor.run(setOf(events7)) }
        runCurrent()
        val result = worker(executor).doWork()
        val success = assertIs<ListenableWorker.Result.Success>(result)
        assertEquals(RetentionOutcome.ALREADY_RUNNING.name, success.outputData.getString(RetentionWorker.KEY_OUTCOME))
        gate.complete(Unit)
        assertEquals(RetentionOutcome.COMPLETED, first.await().outcome)
    }

    @Test
    fun outputHoldsNoErrorForACleanRun() {
        val data = RetentionWorker.outputOf(RetentionReport(RetentionOutcome.COMPLETED, deletedRows = 4, freedBytes = 9))
        assertEquals(4L, data.getLong(RetentionWorker.KEY_DELETED_ROWS, -1))
        assertEquals(9L, data.getLong(RetentionWorker.KEY_FREED_BYTES, -1))
        assertEquals(null, data.getString(RetentionWorker.KEY_ERROR))
    }

    @Test
    fun dailyWorkIsQueuedOnceWithItsConditions() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        val workManager = WorkManager.getInstance(context)
        RetentionWorker.schedule(workManager)
        val first = infos(workManager).single()
        RetentionWorker.schedule(workManager)
        val second = infos(workManager).single()
        assertEquals(first.id, second.id)
        assertEquals(TimeUnit.HOURS.toMillis(RetentionWorker.PERIOD_HOURS), second.periodicityInfo?.repeatIntervalMillis)
        assertTrue(second.constraints.requiresBatteryNotLow())
        assertFalse(second.constraints.requiresStorageNotLow())
        assertTrue(second.state == WorkInfo.State.ENQUEUED || second.state == WorkInfo.State.RUNNING)
    }

    private fun infos(workManager: WorkManager): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWork(RetentionWorker.WORK_NAME).get()
}
