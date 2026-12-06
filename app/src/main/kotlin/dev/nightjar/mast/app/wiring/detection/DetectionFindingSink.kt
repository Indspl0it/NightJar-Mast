package dev.nightjar.mast.app.wiring.detection

import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.runtime.exec.FindingSink
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingRow
import kotlinx.coroutines.CancellationException
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * Where the scheduler's findings go.
 *
 * When the correlator is wired in, every finding goes to it: the correlator stores the findings,
 * groups them into incidents and decides the verdict. Until then, each finding is written to the
 * store's finding table as a live finding with no incident, so no finding is lost and the
 * correlator can read them later.
 *
 * Before that, [observe] sees each finding, in order: the app records the behaviour tags for the
 * second SIM witness gate there, so a finding on the other SIM can find this one. An observer that
 * throws never stops the finding.
 *
 * A failure is passed on: the scheduler counts it as a sink failure and its lane goes on.
 */
internal class DetectionFindingSink(
    private val correlator: CorrelatorSink?,
    private val store: FindingDao,
    private val simIds: SimIdLookup,
    private val observe: (Finding) -> Unit = {},
) : FindingSink {

    override suspend fun accept(findings: List<Finding>) {
        if (findings.isEmpty()) return
        // One line for each batch, with the analyzers and signal classes only (no identifiers), so the phone log shows
        // whether a detector produced a finding when the timeline has no incident.
        NjLog.i(TAG, "Findings: " + findings.joinToString { it.analyzerId + "/" + it.signalClass.key })
        for (finding in findings) observeSafely(finding)
        val target = correlator
        if (target != null) {
            target.submit(findings)
            return
        }
        for (finding in findings) store.insertFinding(rowOf(finding, simIdOf(finding)))
    }

    private fun observeSafely(finding: Finding) {
        try {
            observe(finding)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // The witness log is a help for one gate; the finding itself must still go on.
        }
    }

    // The SIM row that holds the finding's slot at the finding time. A lookup that fails or knows
    // no SIM leaves the row's SIM empty: the finding is still kept, never dropped or given a guess.
    private suspend fun simIdOf(finding: Finding): Long? {
        if (finding.sim == SimSlot.DEVICE) return null
        return try {
            simIds.simIdForSlot(finding.sim, finding.tsEpochMs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "NightJarDetect"

        /** The origin of every analyzer that ships inside the app package. */
        const val ORIGIN_BUNDLED: String = "bundled"

        /**
         * The store row of [finding], for the SIM row [simId] (null when no SIM row is known or
         * the finding is device-wide).
         *
         * The evidence links are not written: they need the store's event row IDs, and the
         * finding has only bus sequence numbers.
         */
        fun rowOf(finding: Finding, simId: Long?): FindingRow = FindingRow(
            analyzerId = finding.analyzerId,
            analyzerVersion = finding.analyzerVersion,
            analyzerOrigin = ORIGIN_BUNDLED,
            signalId = finding.signalKey,
            severity = finding.rawSeverity.name,
            strength = strengthOf(finding.signalClass),
            reasonKey = finding.reason,
            simId = simId,
            cellKey = finding.cellKey?.let { CellKeys.fromProto(it) },
            tsMs = finding.tsEpochMs,
            gatesEvaluated = gatesJson(finding),
            replayRunId = null,
        )

        /** The row strength: "strong", "medium" or "weak". A corroboration counts as weak. */
        fun strengthOf(signalClass: SignalClass): String = when (signalClass) {
            SignalClass.STRONG -> SignalClass.STRONG.key
            SignalClass.MEDIUM -> SignalClass.MEDIUM.key
            SignalClass.WEAK, SignalClass.CORROBORATION -> SignalClass.WEAK.key
        }

        /** The gate results as a JSON list of {gate, fired}, in finding order. */
        fun gatesJson(finding: Finding): String = finding.gatesEvaluated.joinToString(
            separator = ",",
            prefix = "[",
            postfix = "]",
        ) { result -> "{\"gate\":" + jsonString(result.id.id) + ",\"fired\":" + result.fired + "}" }

        private fun jsonString(value: String): String {
            val out = StringBuilder(value.length + 2)
            out.append('"')
            for (c in value) {
                when {
                    c == '"' -> out.append("\\\"")
                    c == '\\' -> out.append("\\\\")
                    c < ' ' -> out.append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", c.code))
                    else -> out.append(c)
                }
            }
            out.append('"')
            return out.toString()
        }
    }
}
