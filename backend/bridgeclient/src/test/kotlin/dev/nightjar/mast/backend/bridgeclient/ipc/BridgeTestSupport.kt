package dev.nightjar.mast.backend.bridgeclient.ipc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** Session values with synthetic data only. */
internal fun testConfig(maskSet: MaskSet = MaskSet.MASK_SET_STANDARD): BridgeSessionConfig = BridgeSessionConfig(
    appVersion = "1.0-test",
    identifierSalt = ByteArray(32) { it.toByte() },
    profileBytes = byteArrayOf(1, 2, 3, 4),
    profileSig = ByteArray(64) { 7 },
    qdbSha256 = ByteArray(32) { 3 },
    qdbs = emptyList(),
    appUid = 10_123,
    certPin = ByteArray(32) { 5 },
    maskSet = maskSet,
)

/** Short time limits, so that the tests run fast on real threads. */
internal val fastTimings = BridgeClientTimings(
    handshakeTimeoutMs = 500L,
    replyGraceMs = 50L,
    defaultCommandTimeoutMs = 200L,
)

internal fun newClient(
    bridge: BridgeTransport,
    timings: BridgeClientTimings = fastTimings,
    config: BridgeSessionConfig? = testConfig(),
    cursorStore: CursorStore = CursorStore.NONE,
    connectTriggers: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow(),
    restartLedger: ModemRestartLedger = ModemRestartLedger(),
): BridgeClient = BridgeClient(
    transport = bridge,
    configSource = object : BridgeSessionConfigSource {
        override suspend fun current(): BridgeSessionConfig? = config
    },
    ioDispatcher = Dispatchers.IO,
    elapsedNanos = System::nanoTime,
    timings = timings,
    cursorStore = cursorStore,
    connectTriggers = connectTriggers,
    restartLedger = restartLedger,
)

/** Resume point in memory, as a file that survives a client. */
internal class MemoryCursorStore(@Volatile var value: Long? = null) : CursorStore {
    override fun load(): Long? = value

    override fun save(nextSeq: Long): Boolean {
        value = nextSeq
        return true
    }
}

/**
 * Runs a test on real threads: the client uses blocking streams, so virtual time does not
 * apply. The test fails after 30 s.
 */
internal fun runBridgeTest(block: suspend CoroutineScope.() -> Unit): TestResult =
    runTest(timeout = 30.seconds) {
        withContext(Dispatchers.IO) { block() }
    }

internal suspend fun BridgeClient.awaitHealth(
    timeoutMs: Long = 5_000L,
    predicate: (BridgeHealth) -> Boolean,
): BridgeHealth = withTimeout(timeoutMs) { health.first(predicate) }

internal suspend fun BridgeClient.awaitUp(): BridgeHealth = awaitHealth { it.state == BridgeState.UP }

/** Waits until [condition] is true, checking every 5 ms. */
internal suspend fun eventually(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    withTimeout(timeoutMs) {
        while (!condition()) delay(5L)
    }
}

/** Collects the events of [client] into a list until the job is cancelled. */
internal fun CoroutineScope.collectEvents(client: BridgeClient): Pair<Job, CopyOnWriteArrayList<NormalizedEvent>> {
    val events = CopyOnWriteArrayList<NormalizedEvent>()
    val job = launch { client.events.collect { events.add(it) } }
    return job to events
}

/** Ring sequence numbers of delivered events. Gap markers show as -1. */
internal fun List<NormalizedEvent>.ringSeqs(): List<Long> =
    map { if (it.monitoring_gap != null) -1L else it.ts_elapsed_ns }
