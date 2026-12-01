package dev.nightjar.mast.app.wiring.restart

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import kotlinx.coroutines.Dispatchers
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import javax.inject.Singleton

/**
 * Binds the [RestartActions] of the app: the modem restart and the phone process restart, with the
 * root shell of the bridge launcher. They do not use the guarded writer or the journal, because
 * they write nothing to the modem. The modem processor names come from the device profile. The
 * start and end markers of each restart go on the event bus ([BusRestartMarkers]).
 */
@Module
@InstallIn(SingletonComponent::class)
object RestartWiringModule {

    @Provides
    @Singleton
    fun restartActions(subsystems: ModemSubsystems, calls: CallContext, bus: EventBus): RestartActions =
        RootRestartActions(
            BridgeLauncher.SuShell(),
            Dispatchers.IO,
            modemNames = { subsystems.names() },
            calls = calls,
            markers = BusRestartMarkers(bus, System::currentTimeMillis, SystemClock::elapsedRealtimeNanos),
        )
}

/**
 * Publishes the restart markers on the event bus as device-wide enforcement events of the feature
 * [RootRestartActions.MARKER_FEATURE]. The detectors read every NightJar enforcement event as an
 * own change, so the crash correlator does not report the phone process crash or the modem restart
 * that NightJar caused, and the loss detectors stay quiet during the restart.
 *
 * Phases: start [EnforcementEvent.Phase.PHASE_BEGIN]; end [EnforcementEvent.Phase.PHASE_COMMITTED]
 * when the restart is done, else [EnforcementEvent.Phase.PHASE_FAILED]. Never the applied phase: no
 * radio setting changed, so the service-lost watcher must not show a notice for it.
 *
 * [RestartMarkers.mark] suspends while the bus buffer is full, so a marker is never dropped. The
 * start marker is published before the restart touches the phone.
 */
internal class BusRestartMarkers(
    private val bus: EventBus,
    private val wallMs: () -> Long,
    private val elapsedNs: () -> Long,
) : RestartMarkers {
    private var lastSeq = 0L

    override suspend fun mark(actionId: String, txn: Long, outcome: RestartOutcome?) {
        val wall = wallMs()
        bus.publish(listOf(event(actionId, txn, outcome, nextSeq(wall), elapsedNs(), wall)))
    }

    /** Sequence numbers from the wall time that never go back. */
    @Synchronized
    private fun nextSeq(wall: Long): Long {
        val base = if (wall > (Long.MAX_VALUE - SEQ_OFFSET) / SEQ_PER_MS) {
            Long.MAX_VALUE
        } else {
            wall.coerceAtLeast(0L) * SEQ_PER_MS + SEQ_OFFSET
        }
        lastSeq = if (lastSeq == Long.MAX_VALUE) lastSeq else maxOf(lastSeq + 1, base)
        return lastSeq
    }

    internal companion object {
        private const val BACKEND: String = "app"
        private const val SCHEMA_MINOR: Int = 0
        private const val DEVICE_SIM: Int = -1
        private const val SEQ_PER_MS: Long = 1_000L
        private const val SEQ_OFFSET: Long = 950L

        /** The journal-style target text of a device-wide restart. */
        const val TARGET: String = "${RootRestartActions.MARKER_FEATURE}/sim$DEVICE_SIM"

        /** The marker event of [actionId] and [txn]: the start when [outcome] is null, else the end. */
        fun event(
            actionId: String,
            txn: Long,
            outcome: RestartOutcome?,
            seq: Long,
            elapsedNs: Long,
            wallMs: Long,
        ): NormalizedEvent = NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = elapsedNs.coerceAtLeast(0L),
            sim = DEVICE_SIM,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = wallMs.coerceAtLeast(0L),
            schema_minor = SCHEMA_MINOR,
            enforcement_event = EnforcementEvent(
                feature_id = RootRestartActions.MARKER_FEATURE,
                action_id = actionId,
                txn_id = txn,
                phase = phaseOf(outcome),
                target = TARGET,
            ),
        )

        fun phaseOf(outcome: RestartOutcome?): EnforcementEvent.Phase = when (outcome) {
            null -> EnforcementEvent.Phase.PHASE_BEGIN
            RestartOutcome.DONE -> EnforcementEvent.Phase.PHASE_COMMITTED
            else -> EnforcementEvent.Phase.PHASE_FAILED
        }
    }
}
