package dev.nightjar.mast.app.wiring.enforcement

import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Gives the modem build (`EXT_BUILD_ID`) from the bridge probe report.
 *
 * - The probe is read-only. It runs at most once at a time.
 * - The first build that the probe reports is kept for the life of the process. A modem firmware
 *   update needs a reboot, which starts a new process, so the kept value cannot become old.
 * - When the bridge is down, the probe fails, the report has no build, or the build is longer than
 *   [MAX_BUILD_CHARS], the build is not known now (null). Nothing is kept, so the next call asks
 *   the bridge again. Never a guess.
 */
class ProbeModemBuildSource(private val probe: DiagProbe) : ModemBuildSource {

    private val lock = Mutex()

    @Volatile
    private var known: String? = null

    override suspend fun currentBuild(): String? {
        known?.let { return it }
        return lock.withLock {
            known ?: read()?.also { known = it }
        }
    }

    private suspend fun read(): String? {
        val report = try {
            probe.probe()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        return report.ext_build_id.trim().takeIf { it.isNotEmpty() && it.length <= MAX_BUILD_CHARS }
    }

    companion object {
        /** The longest build ID that counts, as in the explorer. A longer value is not a build ID. */
        const val MAX_BUILD_CHARS: Int = 128
    }
}
