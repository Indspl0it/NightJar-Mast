package dev.nightjar.mast.backend.aosp.carrier

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.backend.aosp.nfw.hookFreeAvailability
import dev.nightjar.mast.backend.aosp.nfw.probeSource
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.NormalizedEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Publishes carrier config pushes as `CarrierMgmtSession` events (kind carrier config push) with
 * source FW, with the keys that changed.
 *
 * - The collector keeps the last configuration of each SIM slot as privacy-safe text
 *   ([CarrierConfigDiff]) and compares each new configuration with it. [store] keeps these
 *   baselines between app runs, so the first change after a start is compared too.
 * - With no baseline for a slot, or a configuration of another carrier (a new SIM), the new
 *   configuration is the baseline: nothing is known to have changed, so no event. A slot with no
 *   subscription forgets its baseline.
 * - A configuration with no changed key gives no event, because the framework sends the change
 *   callback also when nothing changed (for example at start).
 * - A baseline from [store] is checked again ([CarrierConfigDiff.sanitized]): only valid keys and
 *   hashed or plain values, at most [MAX_SLOTS] slots. A failed load starts with no baseline. A
 *   failed save keeps the baselines in memory, and the next change saves again.
 */
internal class CarrierConfigCollector(
    private val source: CarrierConfigSource,
    private val stamper: EventStamper,
    private val store: CarrierConfigBaselineStore = CarrierConfigBaselineStore.NONE,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Reports whether the framework gave a carrier configuration to the app on this phone. */
    suspend fun probe(timeout: Duration = DEFAULT_PROBE_TIMEOUT): Map<CapabilityId, Availability> {
        val access = probeSource(timeout) { source.probe() }
        return mapOf(CAPABILITY to hookFreeAvailability(CAPABILITY, access))
    }

    /** The events. Each collection starts from the stored baselines. */
    fun events(): Flow<NormalizedEvent> = flow {
        val baselines = HashMap(load())
        source.updates().collect { update ->
            if (update.slot !in 0 until MAX_SLOTS) return@collect
            if (update.subscriptionId == null) {
                if (baselines.remove(update.slot) != null) save(baselines)
                return@collect
            }
            val values = CarrierConfigDiff.snapshotOf(update.values)
            val previous = baselines[update.slot]
            val next = CarrierConfigBaseline(update.carrierId, values)
            if (previous != next) {
                baselines[update.slot] = next
                save(baselines)
            }
            if (previous == null || previous.carrierId != update.carrierId) return@collect
            val (changes, total) = CarrierConfigDiff.diff(previous.values, values)
            if (total == 0) return@collect
            val body = CarrierMgmtSession(
                kind = CarrierMgmtSession.Kind.KIND_CARRIER_CONFIG_PUSH,
                // The callback does not say where the push came from.
                network_trusted = false,
                config_changes = changes,
                config_changes_total = total,
            )
            emit(stamper.envelope(sim = update.slot).copy(carrier_mgmt_session = body))
        }
    }

    private suspend fun load(): Map<Int, CarrierConfigBaseline> = try {
        withContext(ioDispatcher) { store.load() }
            .filterKeys { it in 0 until MAX_SLOTS }
            .mapNotNull { (slot, baseline) -> CarrierConfigDiff.sanitized(baseline)?.let { slot to it } }
            .toMap()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }

    private suspend fun save(baselines: Map<Int, CarrierConfigBaseline>) {
        val copy = HashMap(baselines)
        try {
            withContext(ioDispatcher) { store.save(copy) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Kept in memory. The next change saves again.
        }
    }

    companion object {
        /** The capability that this collector supplies. */
        val CAPABILITY: CapabilityId = CapabilityId("obs.carrier.mgmt")

        /** The most SIM slots kept. */
        const val MAX_SLOTS: Int = 4

        private val DEFAULT_PROBE_TIMEOUT: Duration = 5.seconds
    }
}
