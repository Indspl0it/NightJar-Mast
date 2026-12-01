package dev.nightjar.mast.app.wiring.downloader

import dev.nightjar.mast.downloader.DownloaderGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DownloaderWiringTest {

    @Test
    fun theWorkerFactoryCoversTheAutomaticMapWorker() {
        assertEquals(1, DownloaderGraph.WORKER_CLASS_NAMES.size)
        assertTrue(DownloaderGraph.WORKER_CLASS_NAMES.all { it.startsWith("dev.nightjar.mast.downloader.") })
    }

    @Test
    fun noPlainIdentifierIsKept() = runTest {
        val ids = NoPlainIdentifiers.current()
        assertTrue(ids.imsi.isEmpty() && ids.imei.isEmpty() && ids.iccid.isEmpty() && ids.msisdn.isEmpty())
    }
}
