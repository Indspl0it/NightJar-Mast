package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import nightjar.contract.v1.Health
import nightjar.contract.v1.Source

/** The capabilities of the Qualcomm backend, each with the event source that proves it. */
internal object QualcommCapabilities {
    /** Events that the bridge maps from decoded modem debug strings (source F3). */
    val DECODED_LOG: CapabilityId = CapabilityId("obs.raw.diag")

    /** Metadata of encrypted RRC and NAS log packets (source META). */
    val LOG_METADATA: CapabilityId = CapabilityId("obs.meta.rrc_nas")

    /** Plaintext RRC and NAS log packets, on tier T2 only (source OTA). */
    val PLAINTEXT_OTA: CapabilityId = CapabilityId("obs.ota.plaintext")

    val ALL: Set<CapabilityId> = linkedSetOf(DECODED_LOG, LOG_METADATA, PLAINTEXT_OTA)

    /** Every capability of the backend: the log sources and the detailed capabilities. */
    val PROVIDED: Set<CapabilityId> = LinkedHashSet<CapabilityId>().apply {
        addAll(ALL)
        addAll(QualcommEvidence.ALL)
    }

    /** The bridge needs root access. */
    val ROOT: CapabilityId = CapabilityId("sys.root")
}

/** Modem states that the bridge reports while the modem does not work. */
private val MODEM_NOT_WORKING: Set<String> = setOf("offline", "crashed", "restarting")

/**
 * True when the bridge reports a modem that does not work. "running", "unknown" and an empty
 * state give false: they prove no fault.
 */
internal fun modemNotWorking(status: Health?): Boolean {
    val state = status?.remoteproc_state ?: return false
    return state in MODEM_NOT_WORKING
}

/**
 * The availability of each Qualcomm capability, from the bridge status and the event sources seen.
 *
 * A capability is available only with proof: an event of its source arrived, or the decoder
 * counters in the bridge `Health` frame show records of that kind. A proven capability is
 * degraded while the modem does not work. Without proof:
 * - No open log transport means the diagnostic port is not reachable: unavailable.
 * - Plaintext OTA packets come only on tier T2, so it stays unverified with that reason.
 * - Any other case stays unverified. Unknown never reads as available.
 *
 * A bridge that is not up proves nothing, except an API level mismatch, which is a fact.
 */
internal fun qualcommAvailability(health: BridgeHealth, seen: Set<Source>): Map<CapabilityId, Availability> =
    when (health.state) {
        BridgeState.UP -> {
            val status = health.status
            if (status == null) {
                QualcommCapabilities.ALL.associateWith { unverified(CapabilityReasons.UNVERIFIED) }
            } else {
                upAvailability(status, seen)
            }
        }
        BridgeState.REFUSED -> if (health.reason == BridgeReasons.API_MISMATCH) {
            QualcommCapabilities.ALL.associateWith {
                Availability(
                    status = AvailabilityStatus.UNAVAILABLE,
                    reasonKey = CapabilityReasons.BRIDGE_API_MISMATCH,
                    requiredLevel = null,
                    confidence = AvailabilityConfidence.PROBED,
                )
            }
        } else {
            QualcommCapabilities.ALL.associateWith { unverified(CapabilityReasons.UNVERIFIED) }
        }
        BridgeState.DOWN -> if (health.reason == BridgeReasons.CONNECT_FAILED) {
            // The socket did not open: the bridge does not run, which usually means no root.
            QualcommCapabilities.ALL.associateWith {
                Availability(
                    status = AvailabilityStatus.UNVERIFIED,
                    reasonKey = CapabilityReasons.NEEDS_ROOT,
                    requiredLevel = InstallLevel.L1,
                    confidence = AvailabilityConfidence.INFERRED,
                )
            }
        } else {
            QualcommCapabilities.ALL.associateWith { unverified(CapabilityReasons.UNVERIFIED) }
        }
        BridgeState.UNKNOWN,
        BridgeState.CONNECTING,
        BridgeState.STOPPED,
        -> QualcommCapabilities.ALL.associateWith { unverified(CapabilityReasons.NOT_PROBED) }
    }

private fun upAvailability(status: Health, seen: Set<Source>): Map<CapabilityId, Availability> {
    val decoder = status.decoder
    val logOpen = status.transports.any { it.isNotBlank() }
    val modemDown = modemNotWorking(status)
    // The counters are unsigned 32-bit values in an Int, so a large count reads as negative:
    // compare with zero for "not zero", never with "greater than".
    val proven = mapOf(
        QualcommCapabilities.DECODED_LOG to (Source.SOURCE_F3 in seen || (decoder?.f3_total ?: 0) != 0),
        QualcommCapabilities.LOG_METADATA to (Source.SOURCE_META in seen || (decoder?.meta_total ?: 0) != 0),
        QualcommCapabilities.PLAINTEXT_OTA to (Source.SOURCE_OTA in seen),
    )
    return QualcommCapabilities.ALL.associateWith { capability ->
        when {
            proven[capability] == true && modemDown -> probed(capability, AvailabilityStatus.DEGRADED)
            proven[capability] == true -> probed(capability, AvailabilityStatus.AVAILABLE)
            !logOpen -> probed(capability, AvailabilityStatus.UNAVAILABLE)
            capability == QualcommCapabilities.PLAINTEXT_OTA -> unverified(CapabilityReasons.T2_ONLY)
            else -> unverified(CapabilityReasons.UNVERIFIED)
        }
    }
}

/**
 * The availability of each detailed capability ([QualcommEvidence.ALL]).
 *
 * While the bridge is up with a status frame:
 * - A capability that the status frame proves ([QualcommEvidence.statusEvidence]) is available. It
 *   stays available while the modem does not work, because it reports exactly that.
 * - A capability in [proven] (a bridge event proved it, in this session or on this modem build
 *   before) is available, or degraded while the modem does not work.
 * - Without proof: unavailable when no modem log transport is open (the packet log and the modem
 *   client audit do not use it, so they stay unverified), else unverified. Unknown never reads as
 *   available.
 *
 * In every other bridge state, each detailed capability takes the availability of the decoded
 * modem log in [base]: a bridge that is not up proves nothing.
 */
internal fun detailedAvailability(
    health: BridgeHealth,
    proven: Set<CapabilityId>,
    base: Map<CapabilityId, Availability>,
): Map<CapabilityId, Availability> {
    val status = health.status
    if (health.state != BridgeState.UP || status == null) {
        val fallback = base[QualcommCapabilities.DECODED_LOG] ?: unverified(CapabilityReasons.NOT_PROBED)
        return QualcommEvidence.ALL.associateWith { fallback }
    }
    val logOpen = status.transports.any { it.isNotBlank() }
    val modemDown = modemNotWorking(status)
    val fromStatus = QualcommEvidence.statusEvidence(status)
    return QualcommEvidence.ALL.associateWith { capability ->
        when {
            capability in fromStatus -> probed(capability, AvailabilityStatus.AVAILABLE)
            capability in QualcommEvidence.STATUS_PROVEN -> unverified(CapabilityReasons.UNVERIFIED)
            capability in proven && modemDown -> probed(capability, AvailabilityStatus.DEGRADED)
            capability in proven -> probed(capability, AvailabilityStatus.AVAILABLE)
            !logOpen && capability !in NOT_ON_LOG_TRANSPORT -> probed(capability, AvailabilityStatus.UNAVAILABLE)
            else -> unverified(CapabilityReasons.UNVERIFIED)
        }
    }
}

/** Detailed capabilities whose events do not come over the modem log transport. */
private val NOT_ON_LOG_TRANSPORT: Set<CapabilityId> =
    setOf(QualcommEvidence.EGRESS_NFLOG, QualcommEvidence.AUDIT_MODEM_CLIENTS)

private fun probed(capability: CapabilityId, status: AvailabilityStatus): Availability = Availability(
    status = status,
    reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
    requiredLevel = null,
    confidence = AvailabilityConfidence.PROBED,
)

private fun unverified(reasonKey: String): Availability = Availability(
    status = AvailabilityStatus.UNVERIFIED,
    reasonKey = reasonKey,
    requiredLevel = null,
    confidence = AvailabilityConfidence.INFERRED,
)
