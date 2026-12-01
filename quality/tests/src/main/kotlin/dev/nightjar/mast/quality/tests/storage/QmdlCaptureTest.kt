package dev.nightjar.mast.quality.tests.storage

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.slice.QmdlBridge
import dev.nightjar.mast.recorder.slice.QmdlSliceWriter
import dev.nightjar.mast.recorder.slice.SliceFiles
import dev.nightjar.mast.recorder.slice.SliceKeys
import dev.nightjar.mast.recorder.slice.SliceRow
import dev.nightjar.mast.recorder.slice.SliceStore
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real QMDL slice writer writes no raw modem log file when no incident is open and the user
 * has not started a capture.
 *
 * The writer runs with the raw modem log available, so only the incident and capture rules can
 * stop it. It sees no incident, then an open incident below "suspicious", then no incident
 * again. No file is created, no slice row is written and the bridge ring is never read.
 *
 * The control test proves that the same set-up does see a write: an open "suspicious" incident
 * and a user capture each start a slice.
 *
 * The incident store and the capability registry are partial stand-ins: they answer only the one
 * call that the writer makes (the open incidents, the raw modem log availability) and fail on any
 * other call. Nothing touches the modem, the app or its files.
 */
@RunWith(AndroidJUnit4::class)
class QmdlCaptureTest {

    @Test
    fun noQmdlFileWithoutAnOpenIncidentOrAUserCapture() = runBlocking<Unit> {
        val rig = Rig()
        val job = launch(Dispatchers.Default) { rig.writer.run() }
        try {
            withTimeout(START_TIMEOUT_MS) { rig.open.subscriptionCount.first { it > 0 } }
            delay(QUIET_MS)
            rig.open.value = listOf(incident(1L, Verdict.INFO))
            delay(QUIET_MS)
            rig.open.value = emptyList()
            delay(QUIET_MS)
            assertFalse("A capture that never started cannot stop.", rig.writer.stopOnDemand())
            assertEquals("Slice files created", 0, rig.files.created.get())
            assertEquals("Slice rows written", 0, rig.store.inserted.get())
            assertEquals("Bridge ring reads", 0, rig.bridge.requests.get())
            assertEquals(0L, rig.writer.stats().started)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun controlAnOpenIncidentAndAUserCaptureEachStartASlice() = runBlocking<Unit> {
        val rig = Rig()
        val job = launch(Dispatchers.Default) { rig.writer.run() }
        try {
            withTimeout(START_TIMEOUT_MS) { rig.open.subscriptionCount.first { it > 0 } }
            rig.open.value = listOf(incident(2L, Verdict.WORTH_A_LOOK))
            awaitInserts(rig, 1)
            assertEquals(SliceKeys.REASON_INCIDENT, rig.store.rows().first().reason)

            assertTrue("The user capture did not start.", rig.writer.startOnDemand())
            awaitInserts(rig, 2)
            assertTrue(rig.store.rows().any { it.reason == SliceKeys.REASON_ON_DEMAND })
            rig.writer.stopOnDemand()
            assertTrue("No slice file was created.", rig.files.created.get() >= 2)
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun awaitInserts(rig: Rig, count: Int) {
        withTimeout(WRITE_TIMEOUT_MS) {
            while (rig.store.inserted.get() < count) delay(POLL_MS)
        }
    }

    private fun incident(id: Long, verdict: Verdict): Incident {
        val endNs = SystemClock.elapsedRealtimeNanos() - NS_PER_SECOND
        val endMs = System.currentTimeMillis() - MS_PER_SECOND
        return Incident(
            id = IncidentId(id),
            type = IncidentType.FORCED_2G,
            verdict = verdict,
            verdictBeforeGates = verdict,
            sims = setOf(SimSlot(0)),
            cells = emptyList(),
            startNs = (endNs - NS_PER_SECOND).coerceAtLeast(0L),
            endNs = endNs.coerceAtLeast(0L),
            startEpochMs = endMs - MS_PER_SECOND,
            endEpochMs = endMs,
            open = true,
            foldCount = 1,
            signals = emptyList(),
            gatesApplied = emptySet(),
            actionsTaken = emptyList(),
            userVerdict = UserVerdict.NONE,
            reviewed = false,
        )
    }

    /** The writer with recording stand-ins. */
    private class Rig {
        val open = MutableStateFlow<List<Incident>>(emptyList())
        val bridge = CountingBridge()
        val files = CountingFiles()
        val store = MemorySliceStore()
        val writer = QmdlSliceWriter(
            incidents = partial<IncidentStore> { name, _ ->
                if (name == "observeOpen") open else throw UnsupportedOperationException(name)
            },
            capabilities = partial<CapabilityRegistry> { name, args ->
                if (name != "availabilityOf") throw UnsupportedOperationException(name)
                if (args.firstOrNull() == DIAG_RAW) DIAG_AVAILABLE else null
            },
            clock = object : Clock {
                override fun elapsedNs(): Long = SystemClock.elapsedRealtimeNanos()

                override fun wallMs(): Long = System.currentTimeMillis()
            },
            bridge = bridge,
            files = files,
            store = store,
        )
    }

    /** A bridge whose ring is empty. It counts the reads. */
    private class CountingBridge : QmdlBridge {
        val requests = AtomicInteger()

        override fun window(request: nightjar.contract.v1.QmdlWindowRequest) = emptyFlow<nightjar.contract.v1.QmdlChunk>()
            .also { requests.incrementAndGet() }
    }

    private class CountingFiles : SliceFiles {
        val created = AtomicInteger()

        override fun create(fileName: String): OutputStream {
            created.incrementAndGet()
            return ByteArrayOutputStream()
        }

        override fun delete(fileName: String): Boolean = true
    }

    private class MemorySliceStore : SliceStore {
        private val lock = Any()
        private val rows = LinkedHashMap<Long, SliceRow>()
        val inserted = AtomicInteger()

        fun rows(): List<SliceRow> = synchronized(lock) { rows.values.toList() }

        override suspend fun insert(row: SliceRow): Long = synchronized(lock) {
            val id = rows.size + 1L
            rows[id] = row.copy(id = id)
            inserted.incrementAndGet()
            id
        }

        override suspend fun update(row: SliceRow): Boolean = synchronized(lock) {
            if (row.id !in rows) return@synchronized false
            rows[row.id] = row
            true
        }

        override suspend fun unpinnedBytes(): Long =
            synchronized(lock) { rows.values.filter { it.incidentId == null }.sumOf { it.sizeBytes } }

        override suspend fun writing(): List<SliceRow> =
            synchronized(lock) { rows.values.filter { it.state == SliceKeys.STATE_WRITING } }

        override suspend fun hasCompleteSlice(incidentId: Long): Boolean =
            synchronized(lock) { rows.values.any { it.incidentId == incidentId && it.state == SliceKeys.STATE_COMPLETE } }
    }

    private companion object {
        val DIAG_RAW = CapabilityId("obs.raw.diag")
        val DIAG_AVAILABLE = Availability(AvailabilityStatus.AVAILABLE, "", null, AvailabilityConfidence.PROBED)
        const val START_TIMEOUT_MS = 5_000L
        const val WRITE_TIMEOUT_MS = 10_000L
        const val QUIET_MS = 2_000L
        const val POLL_MS = 50L
        const val NS_PER_SECOND = 1_000_000_000L
        const val MS_PER_SECOND = 1_000L

        /**
         * An instance of [T] that answers each call with [answer] (method name, arguments). The
         * object methods answer as for a plain object.
         */
        inline fun <reified T : Any> partial(noinline answer: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "partial ${T::class.java.simpleName}"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> answer(method.name, args ?: emptyArray())
                }
            } as T
    }
}
