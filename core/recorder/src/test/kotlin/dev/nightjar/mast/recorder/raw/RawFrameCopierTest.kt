package dev.nightjar.mast.recorder.raw

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import dev.nightjar.mast.recorder.events.RecordedEvent
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RawSource
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RawFrameCopierTest {

    /**
     * A bridge with a ring of [capacity] frames. References count from 0 in append order; once
     * the ring wraps, the oldest references are not found any more.
     */
    private class FakeRing(private val capacity: Int) : RawFrameBridge {
        private val frames = ArrayList<Pair<RawSource, ByteString>>()
        val requests = ArrayList<RawFrameRead>()
        var throwNext = 0
        var statusNext: ExtStatus? = null
        var wrongIdNext = false
        var extraItem = false

        fun append(source: RawSource, data: ByteString): Long {
            frames += source to data
            return frames.size - 1L
        }

        override suspend fun read(request: RawFrameRead): RawFrameReadResult {
            requests += request
            if (throwNext > 0) {
                throwNext--
                throw IOException("synthetic bridge failure")
            }
            statusNext?.let {
                statusNext = null
                return RawFrameReadResult(request_id = request.request_id, version = 1, status = it)
            }
            val oldest = maxOf(0, frames.size - capacity)
            val items = request.raw_refs.map { ref ->
                val frame = frames.getOrNull(ref.toInt())
                if (request.boot_id != BOOT || ref < oldest || frame == null) {
                    RawFrameReadResult.Item(raw_ref = ref, status = ExtStatus.EXT_STATUS_NOT_FOUND)
                } else {
                    RawFrameReadResult.Item(raw_ref = ref, status = ExtStatus.EXT_STATUS_OK, source = frame.first, data_ = frame.second)
                }
            }.toMutableList()
            if (extraItem) {
                items += RawFrameReadResult.Item(raw_ref = 999_999L, status = ExtStatus.EXT_STATUS_OK, source = RawSource.RAW_SOURCE_F3, data_ = mtrace(1))
            }
            val id = if (wrongIdNext) request.request_id + 1 else request.request_id
            wrongIdNext = false
            return RawFrameReadResult(request_id = id, version = 1, status = ExtStatus.EXT_STATUS_OK, items = items)
        }
    }

    /** The store tables in memory: the recorded events that are visible, and the raw_frames rows. */
    private class MemoryRawStore : RawFrameStore {
        val events = LinkedHashMap<Long, MutableList<EvidenceEvent>>()
        val rows = LinkedHashMap<Pair<String, Long>, CopiedFrame>()
        var failWrites = 0

        fun add(event: EvidenceEvent) {
            events.getOrPut(event.seq) { mutableListOf() } += event
        }

        override suspend fun evidence(eventSeqs: Collection<Long>): List<EvidenceEvent> =
            eventSeqs.flatMap { events[it].orEmpty() }

        override suspend fun existing(bootId: String, rawRefs: Collection<Long>): Set<Long> =
            rawRefs.filter { (bootId to it) in rows }.toSet()

        override suspend fun write(frames: List<CopiedFrame>) {
            if (failWrites > 0) {
                failWrites--
                throw IOException("synthetic store failure")
            }
            for (frame in frames) rows.putIfAbsent(frame.bootId to frame.rawRef, frame)
        }

        fun row(ref: Long): CopiedFrame? = rows[BOOT to ref]
    }

    /** The outside events as flows that a test emits by hand. */
    private class FakeTriggers : RawCopyTriggers {
        val sessions = MutableSharedFlow<Unit>()
        val commits = MutableSharedFlow<Long>()
        override fun bridgeSessions(): Flow<Unit> = sessions
        override fun eventCommits(): Flow<Long> = commits
    }

    private val ring = FakeRing(capacity = 4)
    private val store = MemoryRawStore()
    private val incidents = FakeIncidentStore()
    private val copier = RawFrameCopier(incidents, ring, store)

    private fun incident(id: Long, vararg seqs: Long, verdict: Verdict = Verdict.LIKELY_ATTACK): Incident {
        val base = DesignSeed.attackIncident()
        val finding = base.signals.first().copy(evidenceSeqs = seqs.toList())
        return base.copy(id = IncidentId(id), verdict = verdict, open = true, signals = listOf(finding))
    }

    private fun event(seq: Long, vararg refs: Long, type: Int = NAS_TYPE, bootId: String = BOOT) =
        EvidenceEvent(seq = seq, bootId = bootId, tsMs = TS, type = type, rawRefs = refs.toList())

    @Test
    fun copiesTheReferencedFramesWithinFiveSecondsOfTheIncidentOpening() = runTest {
        val a = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(client = 7)))
        val b = ring.append(RawSource.RAW_SOURCE_QMI_INDICATION, QMI)
        backgroundScope.launch { copier.run() }
        runCurrent()

        incidents.upsert(incident(1, 501L))
        runCurrent()
        // The evidence event reaches the store two seconds after the incident opens.
        advanceTimeBy(2_000)
        store.add(event(501L, a, b))
        // The app tells the copier that events were stored. No timer looks for them.
        copier.retryNow()
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()

        assertThat(store.row(a)?.available).isTrue()
        assertThat(store.row(a)?.codec).isEqualTo(RawFrameClassifier.CODEC_DIAG_HDLC)
        assertThat(store.row(a)?.logCode).isEqualTo(7)
        assertThat(store.row(a)?.tsMs).isEqualTo(TS)
        assertThat(store.row(b)?.codec).isEqualTo(RawFrameClassifier.CODEC_QMI)
        assertThat(store.row(b)?.bytes).isEqualTo(QMI)
        assertThat(copier.pending).isFalse()
    }

    @Test
    fun aFrameTheRingOverwroteIsUnavailableAndTheSnapshotCompletes() = runTest {
        val refs = (0 until 6).map { ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(it))) }
        store.add(event(10L, *refs.toLongArray()))

        copier.onOpen(listOf(incident(1, 10L)))

        // A ring of 4 frames lost the first 2.
        for (ref in refs.take(2)) {
            assertThat(store.row(ref)?.available).isFalse()
            assertThat(store.row(ref)?.bytes).isNull()
        }
        for (ref in refs.drop(2)) assertThat(store.row(ref)?.available).isTrue()
        assertThat(copier.stats().unavailableFrames).isEqualTo(2)
        assertThat(copier.stats().copiedFrames).isEqualTo(4)
        assertThat(copier.pending).isFalse()
    }

    @Test
    fun framesOfAnotherBootAreRecordedAsUnavailable() = runTest {
        ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(10L, 0L, bootId = OTHER_BOOT))

        copier.onOpen(listOf(incident(1, 10L)))

        assertThat(store.rows[OTHER_BOOT to 0L]?.available).isFalse()
        assertThat(ring.requests.single().boot_id).isEqualTo(OTHER_BOOT)
    }

    @Test
    fun theIdentifierFlagFollowsTheEventAndTheFrame() = runTest {
        val sim = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(3)))
        val nas = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(4)))
        val uim = ring.append(RawSource.RAW_SOURCE_OTA, DiagHdlc.frame(logPacket(0x1098)))
        val unknown = ring.append(RawSource.RAW_SOURCE_QMI_INDICATION, QMI)
        store.add(event(1L, sim, type = SIM_CHANGED_TYPE))
        store.add(event(2L, nas, type = NAS_TYPE))
        store.add(event(3L, uim, type = NAS_TYPE))
        store.add(event(4L, unknown, type = 70))

        copier.onOpen(listOf(incident(1, 1L, 2L, 3L, 4L)))

        assertThat(store.row(sim)?.identifierBearing).isTrue()
        assertThat(store.row(nas)?.identifierBearing).isFalse()
        assertThat(store.row(uim)?.identifierBearing).isTrue()
        assertThat(store.row(uim)?.logCode).isEqualTo(0x1098)
        assertThat(store.row(unknown)?.identifierBearing).isTrue()
    }

    @Test
    fun anUnframedDiagPacketIsStoredFramed() = runTest {
        val packet = mtrace(5)
        val ref = ring.append(RawSource.RAW_SOURCE_F3, packet)
        store.add(event(1L, ref))

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(store.row(ref)?.bytes).isEqualTo(DiagHdlc.frame(packet))
    }

    @Test
    fun aFrameOfUnknownSourceIsUnavailableAndBearsIdentifiers() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_UNSPECIFIED, QMI)
        store.add(event(1L, ref))

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(store.row(ref)?.available).isFalse()
        assertThat(store.row(ref)?.identifierBearing).isTrue()
        assertThat(copier.stats().unknownSourceFrames).isEqualTo(1)
    }

    @Test
    fun aFailedBridgeReadIsTriedAgain() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        ring.throwNext = 1

        copier.onOpen(listOf(incident(1, 1L)))
        assertThat(store.row(ref)).isNull()
        assertThat(copier.pending).isTrue()

        copier.retryPending()
        assertThat(store.row(ref)?.available).isTrue()
        assertThat(copier.stats().bridgeFailures).isEqualTo(1)
    }

    @Test
    fun aBusyBridgeOrAWrongRequestIdIsTriedAgain() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        ring.statusNext = ExtStatus.EXT_STATUS_BUSY

        copier.onOpen(listOf(incident(1, 1L)))
        ring.wrongIdNext = true
        copier.retryPending()
        assertThat(store.row(ref)).isNull()

        copier.retryPending()
        assertThat(store.row(ref)?.available).isTrue()
        assertThat(copier.stats().bridgeFailures).isEqualTo(2)
    }

    @Test
    fun aFrameIsKeptWhileTheBridgeFailsAndCopiedWhenANewSessionComes() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        ring.throwNext = Int.MAX_VALUE
        val triggers = FakeTriggers()
        val withTriggers = RawFrameCopier(incidents, ring, store, triggers)
        backgroundScope.launch { withTriggers.run() }
        runCurrent()

        withTriggers.onOpen(listOf(incident(1, 1L)))
        // Many failed reads never make the copier give up the frame.
        repeat(25) { withTriggers.retryPending() }
        assertThat(store.row(ref)).isNull()
        assertThat(withTriggers.pending).isTrue()
        assertThat(withTriggers.stats().abandonedRefs).isEqualTo(0)

        // The bridge restarts: its new session is the event that can change the outcome.
        ring.throwNext = 0
        runCurrent()
        triggers.sessions.emit(Unit)
        runCurrent()

        assertThat(store.row(ref)?.available).isTrue()
        assertThat(withTriggers.pending).isFalse()
    }

    @Test
    fun aFailedStoreWriteIsTriedAgain() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        store.failWrites = 1

        copier.onOpen(listOf(incident(1, 1L)))
        copier.retryPending()

        assertThat(store.row(ref)?.available).isTrue()
        assertThat(copier.stats().storeFailures).isEqualTo(1)
    }

    @Test
    fun aFrameWithARowIsNotReadAgain() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        store.rows[BOOT to ref] = CopiedFrame(BOOT, ref, TS, RawFrameClassifier.CODEC_DIAG_HDLC, null, false, true, mtrace(1))

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(ring.requests).isEmpty()
        assertThat(copier.pending).isFalse()
    }

    @Test
    fun framesSharedByTwoIncidentsAreReadOnce() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        store.add(event(2L, ref))

        copier.onOpen(listOf(incident(1, 1L)))
        copier.onOpen(listOf(incident(1, 1L), incident(2, 2L)))

        assertThat(ring.requests).hasSize(1)
    }

    @Test
    fun anEventWithoutABootIdIsCountedAndNotRead() = runTest {
        store.add(event(1L, 0L, 1L, bootId = RecordedEvent.UNKNOWN_BOOT_ID))

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(ring.requests).isEmpty()
        assertThat(copier.stats().unknownBootRefs).isEqualTo(2)
    }

    @Test
    fun anEventTheStoreNeverHoldsIsCountedAsMissingOnceTheStorePassedIt() = runTest {
        val triggers = FakeTriggers()
        val withTriggers = RawFrameCopier(incidents, ring, store, triggers)
        backgroundScope.launch { withTriggers.run() }
        runCurrent()
        val open = incident(1, 77L)
        val findingMs = open.signals.first().tsEpochMs

        withTriggers.onOpen(listOf(open))
        assertThat(withTriggers.pending).isTrue()

        // A commit that is still before the finding does not end the lookup.
        runCurrent()
        triggers.commits.emit(findingMs)
        runCurrent()
        assertThat(withTriggers.pending).isTrue()
        assertThat(withTriggers.stats().missingEvents).isEqualTo(0)

        // The store committed an event well after the finding: the missing event was not stored.
        runCurrent()
        triggers.commits.emit(findingMs + RawFrameCopier.ORDER_SLACK_MS)
        runCurrent()
        assertThat(withTriggers.stats().missingEvents).isEqualTo(1)
        assertThat(withTriggers.pending).isFalse()
    }

    @Test
    fun anEventThatReachesTheStoreLaterIsCopiedAtTheNextCommit() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        val triggers = FakeTriggers()
        val withTriggers = RawFrameCopier(incidents, ring, store, triggers)
        backgroundScope.launch { withTriggers.run() }
        runCurrent()
        val open = incident(1, 5L)

        withTriggers.onOpen(listOf(open))
        assertThat(withTriggers.pending).isTrue()
        store.add(event(5L, ref))
        runCurrent()
        triggers.commits.emit(open.signals.first().tsEpochMs)
        runCurrent()

        assertThat(store.row(ref)?.available).isTrue()
        assertThat(withTriggers.pending).isFalse()
    }

    @Test
    fun aFailedStoreCallIsTriedAgainAtTheNextCommit() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        store.failWrites = 1
        val triggers = FakeTriggers()
        val withTriggers = RawFrameCopier(incidents, ring, store, triggers)
        backgroundScope.launch { withTriggers.run() }
        runCurrent()

        withTriggers.onOpen(listOf(incident(1, 1L)))
        assertThat(store.row(ref)).isNull()
        runCurrent()
        triggers.commits.emit(TS)
        runCurrent()

        assertThat(store.row(ref)?.available).isTrue()
    }

    @Test
    fun manyReferencesAreReadInChunksWithNonZeroRequestIds() = runTest {
        val big = FakeRing(capacity = 1_000)
        val refs = (0 until 300).map { big.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(it % 200))) }
        store.add(event(1L, *refs.toLongArray()))
        val copier = RawFrameCopier(incidents, big, store)

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(big.requests.map { it.raw_refs.size }).containsExactly(RawFrameCopier.MAX_REFS_PER_READ, 300 - RawFrameCopier.MAX_REFS_PER_READ)
        assertThat(big.requests.map { it.request_id }.toSet()).hasSize(2)
        assertThat(big.requests.all { it.request_id != 0L && it.version == 1 && it.boot_id == BOOT }).isTrue()
        assertThat(store.rows).hasSize(300)
    }

    @Test
    fun anItemTheRequestDidNotAskForIsIgnored() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))
        ring.extraItem = true

        copier.onOpen(listOf(incident(1, 1L)))

        assertThat(store.rows.keys).containsExactly(BOOT to ref)
        assertThat(copier.stats().rejectedItems).isEqualTo(1)
    }

    @Test
    fun anInfoIncidentHasItsEvidenceFramesCopiedToo() = runTest {
        val ref = ring.append(RawSource.RAW_SOURCE_F3, DiagHdlc.frame(mtrace(1)))
        store.add(event(1L, ref))

        copier.onOpen(listOf(incident(1, 1L, verdict = Verdict.INFO)))

        assertThat(store.row(ref)?.available).isTrue()
    }

    @Test
    fun withoutPortsTheCopierStopsAtOnce() = runTest {
        RawFrameCopier(incidents, bridge = null, store = null).run()
        RawFrameCopier(incidents, bridge = ring, store = null).run()
        assertThat(ring.requests).isEmpty()
    }

    companion object {
        private const val BOOT = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
        private const val OTHER_BOOT = "11111111-2222-3333-4444-555555555555"
        private const val TS = 1_700_000_000_000L
        private const val NAS_TYPE = 32
        private const val SIM_CHANGED_TYPE = 22
        private val QMI: ByteString = byteArrayOf(0x04, 0x01, 0x00, 0x22, 0x00, 0x00, 0x00).toByteString()

        /** An Mtrace F3 text packet without arguments, from [client]. */
        fun mtrace(client: Int): ByteString = byteArrayOf(
            0x9D.toByte(), 0xE5.toByte(), 0x00, client.toByte(), 0x13, 0x40,
            0x01, 0x00, 0x10, 0x20, 0x30, 0x40, 0x11, 0x22, 0x33, 0x44,
        ).toByteString()

        /** A DIAG log packet with [code] and no payload. */
        fun logPacket(code: Int): ByteString = byteArrayOf(
            0x10, 0x00, 0x0C, 0x00, 0x0C, 0x00, (code and 0xFF).toByte(), (code shr 8).toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
        ).toByteString()
    }
}
