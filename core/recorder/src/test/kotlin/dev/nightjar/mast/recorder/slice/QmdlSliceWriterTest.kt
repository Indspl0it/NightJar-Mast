package dev.nightjar.mast.recorder.slice

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCapabilityRegistry
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.recorder.raw.DiagHdlc
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QmdlSliceWriterTest {

    /** One scripted answer of the fake bridge, used instead of the normal answer. */
    private sealed interface Step {
        data object Throw : Step
        data class Status(val status: ExtStatus) : Step
        data object BreakAfterFirstChunk : Step
        data object WrongId : Step
        data object IndexGap : Step
    }

    /** A bridge ring with one DIAG packet every [FRAME_STEP_NS], answered in small chunks. */
    private class FakeQmdlBridge : QmdlBridge {
        val frames = ArrayList<Pair<Long, ByteString>>()
        val requests = ArrayList<QmdlWindowRequest>()
        val script = ArrayDeque<Step>()
        var oldestNs = 0L

        fun stream(fromNs: Long, toNs: Long): ByteString {
            val out = Buffer()
            for ((ts, packet) in frames) if (ts in fromNs..toNs && ts >= oldestNs) out.write(DiagHdlc.frame(packet))
            return out.readByteString()
        }

        override fun window(request: QmdlWindowRequest): Flow<QmdlChunk> = flow {
            requests += request
            val id = request.request_id
            val step = script.removeFirstOrNull()
            when (step) {
                Step.Throw -> throw IOException("synthetic bridge failure")
                is Step.Status -> {
                    emit(QmdlChunk(request_id = id, version = 1, status = step.status, last = true))
                    return@flow
                }
                else -> Unit
            }
            val bytes = stream(request.from_elapsed_ns, request.to_elapsed_ns)
            if (bytes.size > request.max_bytes) {
                emit(QmdlChunk(request_id = id, version = 1, status = ExtStatus.EXT_STATUS_TOO_LARGE, last = true))
                return@flow
            }
            val parts = (0 until bytes.size step CHUNK).map { bytes.substring(it, minOf(bytes.size, it + CHUNK)) }
                .ifEmpty { listOf(ByteString.EMPTY) }
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                val chunk = QmdlChunk(
                    request_id = if (step == Step.WrongId) id + 1 else id,
                    version = 1,
                    status = ExtStatus.EXT_STATUS_OK,
                    index = if (step == Step.IndexGap) index + 1 else index,
                    data_ = part,
                    last = last,
                    total_bytes = if (last) bytes.size.toLong() else 0L,
                )
                emit(chunk)
                if (step == Step.BreakAfterFirstChunk && index == 0 && !last) throw IOException("synthetic break")
            }
        }
    }

    /** Slice files encrypted with AES-GCM under a key that only this fake holds. */
    private class FakeSliceFiles : SliceFiles {
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val stored = LinkedHashMap<String, ByteArray>()
        val deleted = ArrayList<String>()
        var failCreate = false

        override fun create(fileName: String): OutputStream {
            if (failCreate) throw IOException("synthetic create failure")
            return object : ByteArrayOutputStream() {
                override fun close() {
                    stored[fileName] = encrypt(toByteArray(), key)
                }
            }
        }

        override fun delete(fileName: String): Boolean {
            deleted += fileName
            return stored.remove(fileName) != null
        }

        fun decrypt(fileName: String, with: SecretKey = key): ByteString {
            val sealed = stored.getValue(fileName)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, with, GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
            return cipher.doFinal(sealed, 12, sealed.size - 12).toByteString()
        }

        companion object {
            fun encrypt(plain: ByteArray, key: SecretKey): ByteArray {
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                return iv + cipher.doFinal(plain)
            }
        }
    }

    /** The raw_slices table in memory. */
    private class MemorySliceStore : SliceStore {
        val rows = LinkedHashMap<Long, SliceRow>()
        var otherUnpinned = 0L
        private var nextId = 1L

        override suspend fun insert(row: SliceRow): Long {
            val id = nextId++
            rows[id] = row.copy(id = id)
            return id
        }

        override suspend fun update(row: SliceRow): Boolean {
            if (row.id !in rows) return false
            rows[row.id] = row
            return true
        }

        override suspend fun unpinnedBytes(): Long = otherUnpinned + rows.values.filter { it.incidentId == null }.sumOf { it.sizeBytes }

        override suspend fun writing(): List<SliceRow> = rows.values.filter { it.state == SliceKeys.STATE_WRITING }

        override suspend fun hasCompleteSlice(incidentId: Long): Boolean =
            rows.values.any { it.incidentId == incidentId && it.state == SliceKeys.STATE_COMPLETE }

        fun only(): SliceRow = rows.values.single()
    }

    private val bridge = FakeQmdlBridge()
    private val files = FakeSliceFiles()
    private val store = MemorySliceStore()
    private val incidents = FakeIncidentStore()
    private val capabilities = FakeCapabilityRegistry().apply { set(QmdlSliceWriter.DIAG_RAW, availability(AvailabilityStatus.AVAILABLE)) }

    init {
        // One packet every 10 seconds from 40 minutes before to 70 minutes after the test start.
        var ts = E0 - 40 * MINUTE_NS
        var n = 0
        while (ts <= E0 + 70 * MINUTE_NS) {
            bridge.frames += ts to packet(n++)
            ts += FRAME_STEP_NS
        }
    }

    private fun TestScope.clock(): Clock = object : Clock {
        override fun elapsedNs(): Long = E0 + testScheduler.currentTime * NS_PER_MS
        override fun wallMs(): Long = WALL0 + testScheduler.currentTime
    }

    /** One raw modem log record per element. The writer appends after each one in these tests. */
    private val frames = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    private fun TestScope.writer(): QmdlSliceWriter =
        QmdlSliceWriter(incidents, capabilities, clock(), bridge, files, store, RawFrameSignal { frames }, appendEveryFrames = 1L)

    /** Lets [ms] pass, then one record arrives. No timer wakes the writer: only the record does. */
    private fun TestScope.advanceAndTick(ms: Long) {
        advanceTimeBy(ms)
        frames.tryEmit(Unit)
        runCurrent()
    }

    private fun TestScope.start(writer: QmdlSliceWriter): Job = backgroundScope.launch { writer.run() }.also { runCurrent() }

    private fun incident(
        id: Long,
        verdict: Verdict = Verdict.WORTH_A_LOOK,
        startMin: Long = -2,
        endMin: Long = -1,
    ): Incident = DesignSeed.attackIncident().copy(
        id = IncidentId(id),
        verdict = verdict,
        open = true,
        startNs = E0 + startMin * MINUTE_NS,
        endNs = E0 + endMin * MINUTE_NS,
        startEpochMs = WALL0 + startMin * MINUTE_MS,
        endEpochMs = WALL0 + endMin * MINUTE_MS,
    )

    private fun packetsOf(row: SliceRow): List<ByteString> = DiagHdlc.split(files.decrypt(row.fileName)).packets

    private fun expected(fromNs: Long, toNs: Long): List<ByteString> =
        bridge.frames.filter { it.first in fromNs..toNs && it.first >= bridge.oldestNs }.map { it.second }

    @Test
    fun anIncidentSliceCoversFiveMinutesOnEachSideAndParses() = runTest {
        start(writer())
        incidents.upsert(incident(1))
        runCurrent()
        repeat(5) { advanceAndTick(MINUTE_MS) }
        advanceAndTick(1L)

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(row.reason).isEqualTo(SliceKeys.REASON_INCIDENT)
        assertThat(row.incidentId).isEqualTo(1L)
        assertThat(row.kind).isEqualTo(SliceKeys.KIND_QMDL)
        assertThat(row.fromMs).isEqualTo(WALL0 - 7 * MINUTE_MS)
        assertThat(row.toMs).isEqualTo(WALL0 + 4 * MINUTE_MS)
        // The decrypted slice parses into exactly the packets of the window, both ends included.
        assertThat(packetsOf(row)).isEqualTo(expected(E0 - 7 * MINUTE_NS, E0 + 4 * MINUTE_NS))
        val plain = files.decrypt(row.fileName)
        assertThat(row.sizeBytes).isEqualTo(plain.size.toLong())
        assertThat(row.sha256).isEqualTo(sha256Hex(plain))
        // The part after the incident start was appended in several requests.
        assertThat(bridge.requests.size).isGreaterThan(2)
        assertThat(bridge.requests.zipWithNext().all { (a, b) -> b.from_elapsed_ns == a.to_elapsed_ns + 1 }).isTrue()
        assertThat(bridge.requests.all { it.request_id != 0L && it.version == 1 }).isTrue()
    }

    @Test
    fun withoutRecordsNoTimerAppendsOrClosesTheSlice() = runTest {
        start(writer())
        incidents.upsert(incident(1))
        runCurrent()
        val first = bridge.requests.size
        advanceTimeBy(60 * MINUTE_MS)
        runCurrent()

        assertThat(bridge.requests).hasSize(first)
        assertThat(store.only().state).isEqualTo(SliceKeys.STATE_WRITING)

        // The first record after the end of the window closes the slice.
        frames.tryEmit(Unit)
        runCurrent()
        assertThat(store.only().state).isEqualTo(SliceKeys.STATE_COMPLETE)
    }

    @Test
    fun theWriterAppendsAfterTheSetNumberOfRecordsOnly() = runTest {
        val writer = QmdlSliceWriter(
            incidents, capabilities, clock(), bridge, files, store, RawFrameSignal { frames }, appendEveryFrames = 3L,
        )
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        val first = bridge.requests.size

        advanceTimeBy(MINUTE_MS)
        repeat(2) { frames.tryEmit(Unit) }
        runCurrent()
        assertThat(bridge.requests).hasSize(first)

        frames.tryEmit(Unit)
        runCurrent()
        assertThat(bridge.requests).hasSize(first + 1)
    }

    @Test
    fun anUpdateMovesThePostWindowEnd() = runTest {
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(2 * MINUTE_MS)
        incidents.upsert(incident(1, endMin = 1))
        runCurrent()
        advanceAndTick(5 * MINUTE_MS)
        runCurrent()

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(row.toMs).isEqualTo(WALL0 + 6 * MINUTE_MS)
        assertThat(packetsOf(row)).isEqualTo(expected(E0 - 7 * MINUTE_NS, E0 + 6 * MINUTE_NS))
        assertThat(writer.stats().shortened).isEqualTo(0)
    }

    @Test
    fun sliceFilesAreUnreadableWithoutTheFileKey() = runTest {
        start(writer())
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(5 * MINUTE_MS + 1)
        runCurrent()

        val row = store.only()
        val plain = files.decrypt(row.fileName)
        val onDisk = files.stored.getValue(row.fileName).toByteString()
        assertThat(onDisk.indexOf(plain.substring(0, 32))).isEqualTo(-1)
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertThrows(GeneralSecurityException::class.java) { files.decrypt(row.fileName, otherKey) }
    }

    @Test
    fun anInfoIncidentOrAMissingModemLogGivesNoSlice() = runTest {
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1, verdict = Verdict.INFO))
        runCurrent()
        capabilities.set(QmdlSliceWriter.DIAG_RAW, availability(AvailabilityStatus.UNAVAILABLE))
        incidents.upsert(incident(2))
        runCurrent()
        capabilities.setAvailability(emptyMap())
        incidents.upsert(incident(3))
        runCurrent()
        advanceAndTick(10 * MINUTE_MS)

        assertThat(store.rows).isEmpty()
        assertThat(bridge.requests).isEmpty()
        assertThat(writer.stats().skippedNoDiag).isAtLeast(2)
    }

    @Test
    fun anIncidentFromAnEarlierBootGivesNoSlice() = runTest {
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1, startMin = 1, endMin = 2))
        runCurrent()

        assertThat(store.rows).isEmpty()
        assertThat(writer.stats().skippedEarlierBoot).isEqualTo(1)
    }

    @Test
    fun anIncidentThatAlreadyHasASliceGetsNoSecondOne() = runTest {
        store.rows[9] = SliceRow(9, SliceKeys.KIND_QMDL, 0, 1, "old.qmdl", 10, "ab", 1L, SliceKeys.REASON_INCIDENT, SliceKeys.STATE_COMPLETE, 0)
        start(writer())
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(10 * MINUTE_MS)

        assertThat(store.rows.keys).containsExactly(9L)
        assertThat(bridge.requests).isEmpty()
    }

    @Test
    fun aSliceThatAKilledProcessLeftIsSetToFailedAtTheNextStart() = runTest {
        store.rows[4] = SliceRow(4, SliceKeys.KIND_QMDL, 0, 1, "killed.qmdl", 500, "", 1L, SliceKeys.REASON_INCIDENT, SliceKeys.STATE_WRITING, 0)
        val writer = writer()
        start(writer)

        assertThat(store.rows.getValue(4).state).isEqualTo(SliceKeys.STATE_FAILED)
        assertThat(store.rows.getValue(4).sizeBytes).isEqualTo(0)
        assertThat(files.deleted).containsExactly("killed.qmdl")
        assertThat(writer.stats().recovered).isEqualTo(1)
    }

    @Test
    fun monitoringOffFinishesTheSliceWithWhatItHolds() = runTest {
        val writer = writer()
        val job = start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(MINUTE_MS)
        job.cancel()
        runCurrent()

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(packetsOf(row)).isEqualTo(expected(E0 - 7 * MINUTE_NS, E0 + MINUTE_NS))
        assertThat(row.sha256).isEqualTo(sha256Hex(files.decrypt(row.fileName)))
        assertThat(writer.stats().shortened).isEqualTo(1)
    }

    @Test
    fun aBridgeFailureBeforeTheFirstByteFailsTheSliceAndIsNotAskedAgain() = runTest {
        bridge.script += Step.Throw
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        // Neither time nor the next records ask again.
        advanceTimeBy(60 * MINUTE_MS)
        repeat(3) { advanceAndTick(MINUTE_MS) }
        advanceAndTick(10 * MINUTE_MS)

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_FAILED)
        assertThat(files.deleted).containsExactly(row.fileName)
        assertThat(bridge.requests).hasSize(1)
        assertThat(writer.stats().bridgeFailures).isEqualTo(1)
    }

    @Test
    fun aStreamThatBreaksAfterItsFirstBytesEndsTheSlice() = runTest {
        bridge.script += Step.BreakAfterFirstChunk
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(10 * MINUTE_MS)

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(row.sizeBytes).isEqualTo(CHUNK.toLong())
        assertThat(bridge.requests).hasSize(1)
        assertThat(writer.stats().shortened).isEqualTo(1)
    }

    @Test
    fun aRefusedWindowWithoutBytesFailsAndDeletesTheFile() = runTest {
        bridge.script += Step.Status(ExtStatus.EXT_STATUS_REFUSED)
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()
        advanceAndTick(10 * MINUTE_MS)

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_FAILED)
        assertThat(files.deleted).containsExactly(row.fileName)
        assertThat(files.stored).isEmpty()
    }

    @Test
    fun aFileThatCannotBeMadeFailsTheSlice() = runTest {
        files.failCreate = true
        val writer = writer()
        start(writer)
        incidents.upsert(incident(1))
        runCurrent()

        assertThat(store.only().state).isEqualTo(SliceKeys.STATE_FAILED)
        assertThat(writer.stats().failed).isEqualTo(1)
        assertThat(bridge.requests).isEmpty()
    }

    @Test
    fun anOnDemandSliceStartsAsFarBackAsTheRingHoldsAndEndsAtStop() = runTest {
        bridge.oldestNs = E0 - 10 * MINUTE_NS
        val writer = writer()
        start(writer)

        assertThat(writer.startOnDemand()).isTrue()
        assertThat(writer.startOnDemand()).isFalse()
        assertThat(writer.onDemandRunning.value).isTrue()
        runCurrent()
        advanceAndTick(2 * MINUTE_MS)
        assertThat(writer.stopOnDemand()).isTrue()
        runCurrent()

        val row = store.only()
        assertThat(row.reason).isEqualTo(SliceKeys.REASON_ON_DEMAND)
        assertThat(row.incidentId).isNull()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(row.fromMs).isEqualTo(WALL0 - 30 * MINUTE_MS)
        assertThat(bridge.requests.first().from_elapsed_ns).isEqualTo(E0 - 30 * MINUTE_NS)
        assertThat(packetsOf(row)).isEqualTo(expected(E0 - 30 * MINUTE_NS, E0 + 2 * MINUTE_NS))
        assertThat(writer.onDemandRunning.value).isFalse()
        assertThat(writer.stopOnDemand()).isFalse()
    }

    @Test
    fun anOnDemandSliceEndsAfterSixtyMinutes() = runTest {
        val writer = writer()
        start(writer)
        writer.startOnDemand(lookBackMs = 0L, maxDurationMs = 5 * 60 * MINUTE_MS)
        runCurrent()
        advanceAndTick(61 * MINUTE_MS)
        runCurrent()

        val row = store.only()
        assertThat(row.state).isEqualTo(SliceKeys.STATE_COMPLETE)
        assertThat(row.toMs).isEqualTo(WALL0 + 60 * MINUTE_MS)
        assertThat(writer.onDemandRunning.value).isFalse()
    }

    @Test
    fun theUnpinnedCapBoundsAnOnDemandSlice() = runTest {
        store.otherUnpinned = QmdlSliceWriter.UNPINNED_CAP_BYTES - 150
        val writer = writer()
        start(writer)
        writer.startOnDemand()
        runCurrent()
        advanceAndTick(MINUTE_MS)
        writer.stopOnDemand()
        runCurrent()

        // The bridge may return at most the space that is left under the cap.
        assertThat(bridge.requests.first().max_bytes).isEqualTo(150L)
        assertThat(store.only().sizeBytes).isAtMost(150L)
    }

    @Test
    fun aFullUnpinnedCapGivesNoRequest() = runTest {
        store.otherUnpinned = QmdlSliceWriter.UNPINNED_CAP_BYTES
        val writer = writer()
        start(writer)
        writer.startOnDemand()
        runCurrent()

        assertThat(bridge.requests).isEmpty()
        assertThat(store.only().state).isEqualTo(SliceKeys.STATE_FAILED)
    }

    @Test
    fun theBlockOfAnOnDemandSliceIsNamed() = runTest {
        val writer = writer()
        assertThat(writer.onDemandBlock()).isEqualTo(OnDemandBlock.NOT_RUNNING)
        assertThat(writer.onDemandBlockedReason()).isEqualTo("the slice writer is not running")
        start(writer)
        assertThat(writer.onDemandBlock()).isNull()
        assertThat(writer.onDemandBlockedReason()).isNull()
        assertThat(writer.startOnDemand()).isTrue()
        assertThat(writer.onDemandBlock()).isEqualTo(OnDemandBlock.BUSY)
    }

    @Test
    fun withoutPortsTheWriterStopsAtOnce() = runTest {
        val writer = QmdlSliceWriter(incidents, capabilities, clock(), bridge = null, files = files, store = store)
        writer.run()
        assertThat(writer.startOnDemand()).isFalse()
    }

    companion object {
        private const val NS_PER_MS = 1_000_000L
        private const val MINUTE_MS = 60_000L
        private const val MINUTE_NS = MINUTE_MS * NS_PER_MS
        private const val FRAME_STEP_NS = 10_000L * NS_PER_MS
        private const val E0 = 3 * 60 * MINUTE_NS
        private const val WALL0 = 1_700_000_000_000L
        private const val CHUNK = 7

        /** A DIAG log packet with the number [n], with flag and escape bytes inside. */
        fun packet(n: Int): ByteString = byteArrayOf(
            0x10, 0x00, (n and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), 0x7E, 0x7D, 0x01, 0x02,
        ).toByteString()

        fun availability(status: AvailabilityStatus) = Availability(status, "test", null, AvailabilityConfidence.PROBED)

        fun sha256Hex(bytes: ByteString): String =
            MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
