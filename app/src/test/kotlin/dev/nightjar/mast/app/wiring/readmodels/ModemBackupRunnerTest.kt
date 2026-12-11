package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeBackupStatus
import dev.nightjar.mast.backend.bridgeclient.command.BridgeBackupStatus.Phase
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.backup.BackupPartitionList
import dev.nightjar.mast.enforcement.backup.BackupValidity
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupFailure
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupRun
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class ModemBackupRunnerTest {
    private val names = listOf("modemst1", "modemst2", "fsg")

    private class Store(private val failOn: String? = null) : BackupManifestStore {
        val added = mutableListOf<BackupManifest>()

        override suspend fun add(manifest: BackupManifest): Long {
            if (manifest.partition == failOn) throw IllegalStateException("disk full")
            added += manifest
            return added.size.toLong()
        }

        override suspend fun list(): List<BackupManifest> = added.reversed()

        override suspend fun latest(partition: String): BackupManifest? = added.lastOrNull { it.partition == partition }

        override suspend fun markVerified(id: Long, atMs: Long) = Unit

        override suspend fun markExported(id: Long, atMs: Long) = Unit
    }

    /** A bridge status payload in the bridge layout. */
    private fun status(
        phase: Phase,
        done: Int = 0,
        doneBytes: Long = 0,
        totalBytes: Long = 0,
        limitMs: Long = 0,
        elapsedMs: Long = 0,
        error: String = "",
        backup: List<String>? = null,
        reason: String = BridgeBackupStatus.REASON_NO_VALID_BACKUP,
    ): CommandOutcome {
        val out = ByteArrayOutputStream()
        fun u8(v: Int) = out.write(v)
        fun num(v: Long, bytes: Int) {
            for (i in 0 until bytes) out.write(((v ushr (8 * i)) and 0xFF).toInt())
        }
        fun text(v: String) {
            out.write(v.length)
            out.write(v.toByteArray(Charsets.UTF_8))
        }
        u8(1)
        u8(phase.ordinal)
        num(names.size.toLong(), 4)
        num(done.toLong(), 4)
        num(totalBytes, 8)
        num(doneBytes, 8)
        num(limitMs, 8)
        num(elapsedMs, 8)
        num(1_700_000_000_000L, 8)
        text(error)
        if (backup == null) {
            u8(0)
            text(reason)
        } else {
            u8(1)
            repeat(32) { out.write(0xCD) }
            num(1_700_000_000_000L, 8)
            text("MPSS.TEST.1.0")
            text("1700000000000")
            u8(backup.size)
            for (name in backup) {
                text(name)
                num(4_194_304L, 8)
                repeat(32) { out.write(0xAB) }
            }
        }
        return CommandOutcome.Success(out.toByteArray())
    }

    private fun TestScope.runner(
        start: CommandOutcome,
        polls: List<CommandOutcome> = emptyList(),
        store: Store = Store(),
        partitions: List<String> = names,
    ): Pair<BridgeModemBackupRunner, () -> Int> {
        var polled = 0
        val runner = BridgeModemBackupRunner(
            partitions = BackupPartitionList { partitions },
            startJob = { start },
            readStatus = { polls.getOrElse(polled++) { polls.last() } },
            store = store,
            clock = { 1_700_000_100_000L },
            scope = this,
            jobEvents = jobEvents,
            rereadOn = reconnects,
        )
        return runner to { polled }
    }

    private val jobEvents = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
    private val reconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    private fun jobEvent(phase: String, extra: Map<String, String> = emptyMap()) = NormalizedEvent(
        generic_event = GenericEvent(type = "backup_job", fields = mapOf("phase" to phase) + extra),
    )

    @Test
    fun aJobThatEndsRecordsOneVerifiedManifestPerPartitionInListOrder() = runTest {
        val store = Store()
        val (runner, polled) = runner(
            start = status(Phase.RUNNING),
            polls = listOf(
                status(Phase.DONE, done = 3, doneBytes = 1_000, totalBytes = 1_000, backup = listOf("fsg", "modemst2", "modemst1")),
            ),
            store = store,
        )

        val result = async { runner.run() }
        runCurrent()
        jobEvents.emit(
            jobEvent(
                "progress",
                mapOf("partitions_done" to "1", "partitions_total" to "3", "bytes_done" to "300", "bytes_total" to "1000", "limit_ms" to "90000"),
            ),
        )
        runCurrent()
        assertThat((runner.state.value as ModemBackupRun.Running).donePartitions).isEqualTo(1)
        jobEvents.emit(jobEvent("done"))
        val done = result.await() as ModemBackupRun.Done

        // One status read, after the final event. No read at each step.
        assertThat(polled()).isEqualTo(1)
        assertThat(store.added.map { it.partition }).containsExactlyElementsIn(names).inOrder()
        val first = store.added.first()
        assertThat(first.sha256).isEqualTo("ab".repeat(32))
        assertThat(first.sizeBytes).isEqualTo(4_194_304L)
        assertThat(first.tsMs).isEqualTo(1_700_000_000_000L)
        assertThat(first.location).isEqualTo("bridge:1700000000000/modemst1.img")
        assertThat(first.modemBuild).isEqualTo("MPSS.TEST.1.0")
        assertThat(first.verifiedMs).isEqualTo(1_700_000_100_000L)
        assertThat(done.partitions.map { it.name }).containsExactly("fsg", "modemst1", "modemst2").inOrder()
    }

    @Test
    fun theRunningStateShowsTheProgressOfTheJob() {
        val job = BridgeBackupStatus.parse((status(Phase.RUNNING, done = 2, doneBytes = 250, totalBytes = 1_000) as CommandOutcome.Success).payload)!!.job
        val running = BridgeModemBackupRunner.runningState(names, job)
        assertThat(running.donePartitions).isEqualTo(2)
        assertThat(running.percent).isEqualTo(25)
        assertThat(ModemBackupRun.Running(names).percent).isNull()
    }

    @Test
    fun theStateGoesFromRunningToDoneInTheScope() = runTest {
        val (runner, _) = runner(start = status(Phase.DONE, backup = names))
        runner.start()
        advanceUntilIdle()
        assertThat(runner.state.value).isInstanceOf(ModemBackupRun.Done::class.java)
    }

    @Test
    fun noBackupListStopsBeforeTheBridge() = runTest {
        val (runner, polled) = runner(start = status(Phase.RUNNING), partitions = emptyList())
        assertThat(runner.run()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.NO_PARTITIONS))
        assertThat(polled()).isEqualTo(0)
    }

    @Test
    fun eachStartOutcomeWithoutStatusHasAFailure() = runTest {
        val cases = mapOf(
            // Only a request that never reached the bridge says the bridge is not connected.
            CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, BridgeReplyReasons.NOT_CONNECTED) to ModemBackupFailure.BRIDGE_DOWN,
            CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "down") to ModemBackupFailure.REFUSED,
            CommandOutcome.Refused(RefuseReason.entries.first { it != RefuseReason.NOT_AVAILABLE }, "no") to
                ModemBackupFailure.REFUSED,
            CommandOutcome.Timeout to ModemBackupFailure.TIMEOUT,
            CommandOutcome.Unsupported to ModemBackupFailure.REFUSED,
            CommandOutcome.Failed("x") to ModemBackupFailure.COPY_FAILED,
            CommandOutcome.Success(byteArrayOf(9)) to ModemBackupFailure.COPY_FAILED,
        )
        for ((outcome, failure) in cases) {
            val store = Store()
            val (runner, _) = runner(start = outcome, store = store)
            assertThat(runner.run()).isEqualTo(ModemBackupRun.Failed(failure))
            assertThat(store.added).isEmpty()
        }
    }

    @Test
    fun aFailedJobMapsItsErrorCode() = runTest {
        val cases = mapOf(
            BridgeBackupStatus.ERROR_TIMEOUT to ModemBackupFailure.TIMEOUT,
            BridgeBackupStatus.ERROR_NO_SPACE to ModemBackupFailure.NO_SPACE,
        )
        for ((code, failure) in cases) {
            val (runner, _) = runner(start = status(Phase.RUNNING), polls = listOf(status(Phase.FAILED, error = code)))
            val result = async { runner.run() }
            runCurrent()
            jobEvents.emit(jobEvent("failed", mapOf("error_code" to code)))
            assertThat(result.await()).isEqualTo(ModemBackupRun.Failed(failure))
        }
    }

    @Test
    fun aJobPastItsLimitOrPollsWithoutStatusStopTheWait() = runTest {
        val late = status(Phase.RUNNING, totalBytes = 1_000, limitMs = 10_000, elapsedMs = 50_000)
        val (lateRunner, _) = runner(start = late)
        assertThat(lateRunner.run()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.TIMEOUT))

        val (silentRunner, polled) = runner(start = status(Phase.RUNNING), polls = listOf(CommandOutcome.Timeout))
        val result = async { silentRunner.run() }
        runCurrent()
        repeat(BridgeModemBackupRunner.MAX_POLL_FAILURES) {
            reconnects.emit(Unit)
            runCurrent()
        }
        assertThat(result.await()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.TIMEOUT))
        assertThat(polled()).isEqualTo(BridgeModemBackupRunner.MAX_POLL_FAILURES)
    }

    @Test
    fun aRunningJobIsNeverReadOnATimer() = runTest {
        val (runner, polled) = runner(
            start = status(Phase.RUNNING, totalBytes = 1_000, limitMs = 3_600_000, elapsedMs = 0),
            polls = listOf(status(Phase.DONE, backup = names)),
        )
        val result = async { runner.run() }
        runCurrent()

        advanceTimeBy(30L * 60_000L)
        runCurrent()
        assertThat(polled()).isEqualTo(0)
        assertThat(result.isCompleted).isFalse()

        jobEvents.emit(jobEvent("done"))
        assertThat(result.await()).isInstanceOf(ModemBackupRun.Done::class.java)
        assertThat(polled()).isEqualTo(1)
    }

    @Test
    fun aJobThatEndedWhileDisconnectedIsFoundAtTheNextConnection() = runTest {
        val (runner, polled) = runner(
            start = status(Phase.RUNNING, totalBytes = 1_000, limitMs = 3_600_000),
            polls = listOf(status(Phase.DONE, backup = names)),
        )
        val result = async { runner.run() }
        runCurrent()

        reconnects.emit(Unit)

        assertThat(result.await()).isInstanceOf(ModemBackupRun.Done::class.java)
        assertThat(polled()).isEqualTo(1)
    }

    @Test
    fun onlyBackupJobEventsAreSignals() {
        assertThat(BridgeModemBackupRunner.signalOf(NormalizedEvent())).isNull()
        assertThat(BridgeModemBackupRunner.signalOf(NormalizedEvent(generic_event = GenericEvent(type = "other")))).isNull()
        assertThat(BridgeModemBackupRunner.signalOf(jobEvent("done")))
            .isEqualTo(BridgeModemBackupRunner.Signal.Final)
        assertThat(BridgeModemBackupRunner.signalOf(jobEvent("started"))).isInstanceOf(BridgeModemBackupRunner.Signal.Progress::class.java)
    }

    @Test
    fun aDoneJobWithoutAGateBackupRecordsNothing() = runTest {
        val store = Store()
        val (unknown, _) = runner(
            start = status(Phase.DONE, reason = BridgeBackupStatus.REASON_BUILD_UNKNOWN),
            store = store,
        )
        assertThat(unknown.run()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.COPY_FAILED))
        val (partial, _) = runner(start = status(Phase.DONE, backup = listOf("modemst1", "modemst2")), store = store)
        assertThat(partial.run()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.COPY_FAILED, "fsg"))
        assertThat(store.added).isEmpty()
    }

    @Test
    fun aStoreFailureNamesThePartition() = runTest {
        val (runner, _) = runner(start = status(Phase.DONE, backup = names), store = Store(failOn = "modemst2"))
        assertThat(runner.run()).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.STORE_FAILED, "modemst2"))
    }

    @Test
    fun theValidityFollowsTheBridgeGate() = runTest {
        suspend fun validity(outcome: CommandOutcome, list: List<String> = names): BackupValidity =
            BridgeBackupValidityReader(BackupPartitionList { list }, { outcome }, { 5L }).validity()

        val valid = validity(status(Phase.IDLE, backup = names)) as BackupValidity.Valid
        assertThat(valid.set.modemBuild).isEqualTo("MPSS.TEST.1.0")
        assertThat(valid.set.tsMs).isEqualTo(1_700_000_000_000L)
        assertThat(valid.set.items.map { it.partition }).containsExactlyElementsIn(names).inOrder()
        assertThat(valid.set.items.map { it.location }).contains("bridge:1700000000000/fsg.img")

        assertThat(validity(status(Phase.IDLE, backup = names), list = emptyList())).isEqualTo(BackupValidity.NoPartitions)
        assertThat(validity(status(Phase.IDLE, backup = listOf("modemst1"))))
            .isEqualTo(BackupValidity.Incomplete("modemst2"))
        assertThat(validity(status(Phase.IDLE, reason = BridgeBackupStatus.REASON_BUILD_UNKNOWN)))
            .isEqualTo(BackupValidity.BuildUnknown)
        assertThat(validity(status(Phase.RUNNING))).isEqualTo(BackupValidity.Missing)
        assertThat(validity(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "down"))).isEqualTo(BackupValidity.Unreadable)
        assertThat(validity(CommandOutcome.Success(byteArrayOf(1)))).isEqualTo(BackupValidity.Unreadable)
    }
}
