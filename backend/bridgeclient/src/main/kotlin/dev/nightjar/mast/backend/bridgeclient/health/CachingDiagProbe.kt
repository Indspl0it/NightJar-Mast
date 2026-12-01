package dev.nightjar.mast.backend.bridgeclient.health

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.ProbeReport
import java.util.concurrent.atomic.AtomicLong

/**
 * A [DiagProbe] that runs the bridge probe once per bridge session and modem run, and gives the
 * kept report to every later caller.
 *
 * The bridge probe walks the modem file system and asks the modem for its services: it is slow
 * and it loads the modem. Many parts of the app want its report (the health monitor, the modem
 * build for backups, the export), so they share one result here.
 *
 * - The result is kept until the bridge session changes (a new bridge process or a reconnect), the
 *   modem restarts (the modem processor state in the bridge health goes back to "running" from
 *   another state), or the user asks again ([requestFresh]). Then the next call probes again.
 * - A failed probe (no report, or an error) is kept the same way, so a caller that retries in a
 *   loop does not run the probe in a loop. No timer ends it: only one of the events above does.
 * - One probe runs at a time. Callers that come while it runs wait for its result.
 * - A cancelled call keeps nothing, so the next call probes again.
 */
class CachingDiagProbe(
    private val source: DiagProbe,
    private val health: StateFlow<BridgeHealth>,
    scope: CoroutineScope,
) : DiagProbe {

    private class Entry(val session: Long?, val modemRun: Long, val userRequests: Long, val report: ProbeReport?)

    private val lock = Mutex()

    /** Counts modem restarts seen in the bridge health. */
    private val modemRun = AtomicLong(0L)

    /** Counts the times the user asked for a new probe. */
    private val userRequests = AtomicLong(0L)

    // Guarded by lock.
    private var kept: Entry? = null

    init {
        scope.launch {
            var last: String? = null
            health.collect { current ->
                val state = current.status?.remoteproc_state?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (state == RUNNING && last != null && last != RUNNING) modemRun.incrementAndGet()
                if (state != null) last = state
            }
        }
    }

    override fun requestFresh() {
        userRequests.incrementAndGet()
    }

    override suspend fun probe(): ProbeReport? = lock.withLock {
        val session = health.value.sessionId
        val run = modemRun.get()
        val asked = userRequests.get()
        kept?.let { entry ->
            if (entry.session == session && entry.modemRun == run && entry.userRequests == asked) {
                return@withLock entry.report
            }
        }
        val report = try {
            source.probe()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            kept = Entry(session, run, asked, null)
            throw e
        }
        kept = Entry(session, run, asked, report)
        report
    }

    companion object {
        private const val RUNNING: String = "running"
    }
}
