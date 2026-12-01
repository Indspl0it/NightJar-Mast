package dev.nightjar.mast.backend.bridgeclient.health

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.ProbeReport

/**
 * Checks whether the app can get root through `su`.
 *
 * The app binds the root check of the bridge launcher. It runs `id -u` through `su` and expects
 * `0`. Tests use a fake runner.
 */
fun interface RootAccess {
    /**
     * Runs the root check once. It may suspend while the root manager asks the user. It throws only
     * for cancellation; an implementation reports every other failure as [RootCheck.UNKNOWN].
     */
    suspend fun check(): RootCheck
}

/** The connection part of the bridge client that the monitor uses. */
interface BridgeConnection {
    /** The connection status. */
    val health: StateFlow<BridgeHealth>

    /** Starts the connection loop. A second call while it runs does nothing. */
    fun start()

    /** Stops the connection loop. */
    suspend fun stop()
}

/** The [BridgeConnection] view of this client. */
fun BridgeClient.asBridgeConnection(): BridgeConnection {
    val client = this
    return object : BridgeConnection {
        override val health: StateFlow<BridgeHealth> get() = client.health

        override fun start() = client.start()

        override suspend fun stop() = client.stop()
    }
}

/** Asks the bridge for its probe report. Null when the probe failed or the report is not valid. */
fun interface DiagProbe {
    /** Runs the probe once. */
    suspend fun probe(): ProbeReport?

    /**
     * The user asked for a new check. A probe that keeps its result forgets it, so the next
     * [probe] runs again. A probe that keeps nothing does nothing.
     */
    fun requestFresh() {}
}

/** The [DiagProbe] that sends the probe command through [commands] with [timeoutMs]. */
fun diagProbeOf(commands: BridgeCommands, timeoutMs: Long = 0L): DiagProbe =
    DiagProbe { BridgeCommands.probeReport(commands.probe(timeoutMs)) }

/** Reads the DIAG presence from a probe report. */
object DiagDetection {
    /** The QRTR service number of the modem DIAG command port. */
    const val DIAG_QRTR_SERVICE: Int = 4097

    /**
     * [DiagPresence.PRESENT] when the report lists QRTR service 4097 or the DIAG device opened,
     * [DiagPresence.ABSENT] when it shows neither, [DiagPresence.UNKNOWN] for a null report.
     */
    fun presenceOf(report: ProbeReport?): DiagPresence {
        if (report == null) return DiagPresence.UNKNOWN
        val hasService = report.qrtr_services.any { it.service == DIAG_QRTR_SERVICE }
        return if (hasService || report.diag_reachable) DiagPresence.PRESENT else DiagPresence.ABSENT
    }
}
