package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.research.probe.ProbeAnswer
import dev.nightjar.mast.research.probe.ProbeBridge
import dev.nightjar.mast.research.probe.ProbeCapability
import dev.nightjar.mast.research.probe.ProbeCommand
import dev.nightjar.mast.research.probe.ProbeStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.ProbeReport
import kotlin.coroutines.cancellation.CancellationException

/**
 * The probe wizard port over the read-only device probe of the root bridge (`KIND_PROBE`).
 *
 * The bridge runs the whole probe in one command and answers with one report. The wizard asks one
 * question per step, so the first step starts one probe and every step of the same run reads the
 * same report. The probe runs in [scope], not in the caller: when a step gives up waiting, the
 * next step waits for the same probe, so a slow probe is never started twice.
 *
 * Reuse: a probe that still runs is always shared. A finished report is reused for
 * [REPORT_REUSE_MS], a failure for [FAILURE_REUSE_MS], so one wizard run sees one answer and a new
 * run after that asks the bridge again.
 *
 * Only `KIND_PROBE` is sent, with read-only set. The bridge runs the probe only in research mode
 * and refuses it otherwise; the step then shows as failed.
 *
 * @param probe sends `KIND_PROBE` with the time limit and returns the outcome.
 * @param monotonicMs a clock that never jumps, in milliseconds.
 */
class BridgeProbeBridge(
    private val probe: suspend (timeoutMs: Long) -> CommandOutcome,
    private val scope: CoroutineScope,
    private val monotonicMs: () -> Long,
) : ProbeBridge {

    private val lock = Mutex()

    // The fields below change only while [lock] is held.
    private var current: Deferred<Fetch>? = null
    private var finished: Fetch? = null
    private var finishedAtMs: Long = 0L

    override suspend fun query(command: ProbeCommand): ProbeAnswer {
        // The command set is closed and has no write. This check keeps it that way.
        check(!command.isWrite) { "The probe sends only read commands." }
        return when (val fetch = shared().await()) {
            is Fetch.Report -> ProbeAnswers.answer(command.step, fetch.report)
            is Fetch.Failure -> throw ProbeUnavailableException(fetch.code)
        }
    }

    private suspend fun shared(): Deferred<Fetch> = lock.withLock {
        val old = current
        val now = monotonicMs()
        if (old != null && reusable(old, now)) return@withLock old
        finished = null
        val started = scope.async {
            val result = fetch()
            lock.withLock {
                finished = result
                finishedAtMs = monotonicMs()
            }
            result
        }
        current = started
        started
    }

    /** Called with [lock] held. */
    private fun reusable(old: Deferred<Fetch>, now: Long): Boolean {
        if (old.isActive) return true
        val result = finished ?: return false
        if (old.isCancelled) return false
        val window = if (result is Fetch.Report) REPORT_REUSE_MS else FAILURE_REUSE_MS
        return now - finishedAtMs in 0..window
    }

    private suspend fun fetch(): Fetch {
        val outcome = try {
            probe(PROBE_TIMEOUT_MS)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return Fetch.Failure(error.javaClass.simpleName.ifBlank { CODE_FAILED })
        }
        return when (outcome) {
            is CommandOutcome.Success ->
                BridgeCommands.probeReport(outcome)?.let { Fetch.Report(it) } ?: Fetch.Failure(CODE_BAD_REPORT)
            is CommandOutcome.Refused -> Fetch.Failure(outcome.detail.ifBlank { outcome.reason.name.lowercase() })
            is CommandOutcome.Failed -> Fetch.Failure(outcome.error.ifBlank { CODE_FAILED })
            CommandOutcome.Timeout -> Fetch.Failure(CODE_TIMEOUT)
            CommandOutcome.Unsupported -> Fetch.Failure(CODE_UNSUPPORTED)
        }
    }

    private sealed interface Fetch {
        data class Report(val report: ProbeReport) : Fetch

        data class Failure(val code: String) : Fetch
    }

    companion object {
        /**
         * The time limit of the bridge for one probe. The wizard waits 10 s per step over six
         * steps, so a probe that ends within this limit still reaches a later step.
         */
        const val PROBE_TIMEOUT_MS: Long = 50_000L

        /** How long one report serves later steps and runs. */
        const val REPORT_REUSE_MS: Long = 60_000L

        /** How long one failure serves the other steps of the same run. */
        const val FAILURE_REUSE_MS: Long = 15_000L

        const val CODE_FAILED: String = "probe_failed"
        const val CODE_BAD_REPORT: String = "probe_report_invalid"
        const val CODE_TIMEOUT: String = "probe_timeout"
        const val CODE_UNSUPPORTED: String = "probe_unsupported"
    }
}

/** The probe gave no report. [code] is a short machine code without identifiers. */
class ProbeUnavailableException(val code: String) : Exception(code)

/**
 * Maps the bridge probe report to the answer of one wizard step.
 *
 * Facts hold only device properties (chipset, interface versions, counts and service numbers),
 * never a personal identifier. Capability IDs come from the capability catalog; every capability
 * that the bridge reports is tier L1 (root bridge).
 */
object ProbeAnswers {
    /** The tier of every capability that the bridge probe can see. */
    const val TIER_BRIDGE: String = "L1"

    private const val MAX_LISTED_IDS = 32

    fun answer(step: ProbeStep, report: ProbeReport): ProbeAnswer = when (step) {
        ProbeStep.QRTR_SERVICES -> qrtr(report)
        ProbeStep.DIAG_REACH -> diag(report)
        ProbeStep.OTA_LOG_ENCRYPTION -> ota(report)
        ProbeStep.IRADIO_VERSION -> iradio(report)
        ProbeStep.EFS_TREE -> efs(report)
        ProbeStep.OEM_RIL -> oemRil(report)
    }

    private fun qrtr(report: ProbeReport): ProbeAnswer {
        val services = report.qrtr_services.map { it.service }.distinct().sorted()
        val found = services.isNotEmpty()
        val facts = buildMap {
            if (report.chipset.isNotBlank()) put("chipset", report.chipset)
            put("qrtr_service_count", services.size.toString())
            if (found) put("qrtr_services", services.take(MAX_LISTED_IDS).joinToString(","))
            if (report.sim_count > 0) put("sim_count", report.sim_count.toString())
        }
        val capability = ProbeCapability(
            id = "obs.qmi.console",
            tier = TIER_BRIDGE,
            available = found,
            reason = if (found) null else "no_qrtr_services",
        )
        return ProbeAnswer(found, facts, listOf(capability))
    }

    private fun diag(report: ProbeReport): ProbeAnswer {
        val build = report.ext_build_id.isNotBlank()
        val databaseFound = report.qdbs.isNotEmpty() || report.qdb_sha256.size > 0
        val facts = buildMap {
            put("diag_reachable", report.diag_reachable.toString())
            if (build) put("modem_build", report.ext_build_id)
            put("message_database_found", databaseFound.toString())
        }
        val capabilities = listOf(
            ProbeCapability(
                id = "obs.raw.diag",
                tier = TIER_BRIDGE,
                available = report.diag_reachable,
                reason = if (report.diag_reachable) null else "diag_not_reachable",
            ),
            ProbeCapability(
                id = "obs.modem.build",
                tier = TIER_BRIDGE,
                available = build,
                reason = if (build) null else "no_build_id",
            ),
        )
        return ProbeAnswer(report.diag_reachable, facts, capabilities)
    }

    /**
     * Inside the bridge the probe does not take an over-the-air sample, because the bridge owns
     * the log mask. So false means "not known", never "encrypted".
     */
    private fun ota(report: ProbeReport): ProbeAnswer {
        val plaintext = report.ota_plaintext
        val facts = mapOf("ota_log" to if (plaintext) "plaintext" else "not_known")
        val capability = ProbeCapability(
            id = "obs.ota.plaintext",
            tier = TIER_BRIDGE,
            available = plaintext,
            reason = if (plaintext) null else "not_sampled_by_bridge",
        )
        return ProbeAnswer(plaintext, facts, listOf(capability))
    }

    private fun iradio(report: ProbeReport): ProbeAnswer {
        val version = report.iradio_version.trim()
        val facts = if (version.isEmpty()) emptyMap() else mapOf("iradio_version" to version)
        return ProbeAnswer(version.isNotEmpty(), facts, emptyList())
    }

    private fun efs(report: ProbeReport): ProbeAnswer {
        val facts = mapOf(
            "efs_readable" to report.efs_readable.toString(),
            "efs_write_test_passed" to report.efs_writable_nonmutating.toString(),
        )
        val capability = ProbeCapability(
            id = "obs.efs.read",
            tier = TIER_BRIDGE,
            available = report.efs_readable,
            reason = if (report.efs_readable) null else "efs_not_readable",
        )
        return ProbeAnswer(report.efs_readable, facts, listOf(capability))
    }

    private fun oemRil(report: ProbeReport): ProbeAnswer {
        val ids = report.oem_ril_ids.distinct().sorted()
        val facts = buildMap {
            put("oem_ril_service_count", ids.size.toString())
            if (ids.isNotEmpty()) put("oem_ril_ids", ids.take(MAX_LISTED_IDS).joinToString(","))
        }
        return ProbeAnswer(ids.isNotEmpty(), facts, emptyList())
    }
}
