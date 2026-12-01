package dev.nightjar.mast.app.wiring.contextbus

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * The context snapshot store as the context bus wiring builds it, and the bus while that store is
 * not ready. All values are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class ContextBusWiringModuleTest {
    private val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))

    /** A store whose first read never ends: the store is not ready. */
    private class NotReadyStore : ContextSnapshotStore {
        val gate = CompletableDeferred<Unit>()

        override suspend fun load(sim: SimSlot): ContextSnapshot? {
            gate.await()
            return null
        }

        override suspend fun save(snapshot: ContextSnapshot) = Unit
    }

    private fun TestScope.wiring(store: ContextSnapshotStore): ContextBusWiring {
        val wiring = ContextBusWiring.create(
            records = records,
            stage = ContextEnrichmentStage(records),
            store = store,
            busScope = backgroundScope,
            busClock = BusClock { testScheduler.currentTime * MS },
            laneDispatcher = { StandardTestDispatcher(testScheduler) },
            log = BusLog { _, _ -> },
            wallMs = { WALL_START_MS + testScheduler.currentTime },
            elapsedNs = { testScheduler.currentTime * MS },
        )
        assertThat(wiring.start(workScope = backgroundScope)).isTrue()
        return wiring
    }

    @Test
    fun `the bus delivers events also while the snapshot store is not ready`() = runTest {
        val store = NotReadyStore()
        val wiring = wiring(store)
        val seen = mutableListOf<NormalizedEvent>()
        backgroundScope.launch { wiring.bus.events().collect { if (it.cell_observed != null) seen += it } }
        runCurrent()

        val event = NormalizedEvent(
            seq = 1,
            ts_elapsed_ns = testScheduler.currentTime * MS,
            sim = 0,
            source = Source.SOURCE_QMI,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
            cell_observed = CellObserved(),
        )
        assertThat(wiring.bus.tryPublish(event)).isTrue()
        advanceTimeBy(WINDOW_PASSED_MS)
        runCurrent()

        // The store still blocks, but the bus does not wait for it.
        assertThat(store.gate.isCompleted).isFalse()
        assertThat(seen).containsExactly(event)
    }

    @Test
    fun `building the snapshot store creates no folder, and a read before the first save finds nothing`() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val deviceContext = context.createDeviceProtectedStorageContext()
            val folder = File(File(deviceContext.dataDir, "no_backup"), "context")
            assertThat(folder.exists()).isFalse()

            val store = ContextBusWiringModule.contextSnapshotStore(context)

            assertThat(folder.exists()).isFalse()
            assertThat(store.load(SimSlot(0))).isNull()
            assertThat(folder.exists()).isFalse()
        }

    private companion object {
        const val MS: Long = 1_000_000L
        const val WALL_START_MS: Long = 1_700_000_000_000L

        /** More than the reorder window of the bus. */
        const val WINDOW_PASSED_MS: Long = 300L
    }
}
