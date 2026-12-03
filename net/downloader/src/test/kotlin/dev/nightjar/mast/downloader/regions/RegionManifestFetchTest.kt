package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.audit.AuditHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

class RegionManifestFetchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val harness = AuditHarness(allowList = regionAllowList)
    private val files by lazy { RegionFiles(folder.newFolder("regions"), usableSpace = { Long.MAX_VALUE }) }

    /** A host that never answers: the request waits until the call is cancelled. */
    private class HangingHost : Interceptor {
        val reached = CountDownLatch(1)
        val ended = CountDownLatch(1)

        override fun intercept(chain: Interceptor.Chain): Response {
            reached.countDown()
            try {
                while (!chain.call().isCanceled()) Thread.sleep(POLL_MS)
                throw IOException("Canceled")
            } finally {
                ended.countDown()
            }
        }

        private companion object {
            const val POLL_MS = 5L
        }
    }

    @Test
    fun aStoppedWorkerCancelsTheManifestRequestAtOnce() = runBlocking {
        val host = HangingHost()
        val fetch = RegionManifestFetch(
            regionClient(harness, host),
            regionUrls(regionAllowList),
            files,
            TestManifests.keyPair.public,
            flushLog = { harness.log.flush() },
            log = {},
        )
        var cancelled = false

        val job = launch(Dispatchers.Default) {
            try {
                fetch.fetch(null)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        assertTrue(host.reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the request started")
        job.cancel()

        assertTrue(host.ended.await(WAIT_SECONDS, TimeUnit.SECONDS), "the cancel reached the request")
        job.join()
        assertTrue(cancelled)
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
