package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * The last answer for each call forwarding service of each SIM, from the forwarding events of the
 * event bus. Only an answer with result OK counts: a refused or failed query keeps the last
 * answer. Call waiting, caller ID and barring are not forwarding and are ignored.
 */
class ForwardingFold {
    private val bySim = ConcurrentHashMap<Int, Map<ForwardingState.Service, Boolean>>()

    /** Applies [event] when it holds a forwarding answer. Returns true when the state changed. */
    fun apply(event: NormalizedEvent): Boolean {
        val state = event.forwarding_state ?: return false
        if (event.sim < 0 || state.result != ForwardingState.Result.RESULT_OK) return false
        if (state.service !in FORWARDING_SERVICES) return false
        val before = bySim[event.sim].orEmpty()
        if (before[state.service] == state.active) return false
        bySim[event.sim] = before + (state.service to state.active)
        return true
    }

    /** Forgets the SIM [slot], for example after a SIM change: the next answer is a new baseline. */
    fun forget(slot: Int) {
        bySim.remove(slot)
    }

    /** True when a forwarding service is on, false when all answers say off, null without answers. */
    fun forwarding(slot: Int): Boolean? {
        val answers = bySim[slot]?.values ?: return null
        if (answers.isEmpty()) return null
        return answers.any { it }
    }

    private companion object {
        val FORWARDING_SERVICES = setOf(
            ForwardingState.Service.SERVICE_CFU,
            ForwardingState.Service.SERVICE_CFB,
            ForwardingState.Service.SERVICE_CFNRY,
            ForwardingState.Service.SERVICE_CFNRC,
        )
    }
}

/** A small store of strings, by key. */
interface KeyValueStore {
    /** The value of [key], or null. */
    fun get(key: String): String?

    /** Stores [value] under [key]. */
    fun put(key: String, value: String)
}

/**
 * Tells whether the voicemail number of a SIM changed since the app first saw it. Only a hash of
 * the number is kept. A change stays reported for [CHANGE_WINDOW_MS]. A different subscription in
 * the same slot (a new SIM) starts a new baseline, so a SIM swap is not a change.
 */
class VoicemailWatch(private val store: KeyValueStore) {

    /**
     * Records the number hash [hash] of the SIM in [slot] with subscription [subscriptionId] seen
     * at [nowMs]. Returns true when the number changed lately, false when not, null when [hash] is
     * null (the number cannot be read).
     */
    fun observe(slot: Int, subscriptionId: Int, hash: String?, nowMs: Long): Boolean? {
        if (hash == null) return null
        val key = "$slot:$subscriptionId"
        val saved = store.get("hash:$key")
        if (saved == null) {
            store.put("hash:$key", hash)
            return false
        }
        if (saved != hash) {
            store.put("hash:$key", hash)
            store.put("changed:$key", nowMs.toString())
            return true
        }
        val changedAt = store.get("changed:$key")?.toLongOrNull() ?: return false
        return nowMs - changedAt in 0 until CHANGE_WINDOW_MS
    }

    companion object {
        /** How long a change of the voicemail number stays reported: 30 days. */
        const val CHANGE_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}

/**
 * The remote-change state of each SIM for the Health screen.
 *
 * - Call forwarding: from [forwarding] (the answers of the network on the event bus).
 * - SIM apps: true when an incident of the type "SIM command" about the SIM started in the last
 *   [INCIDENT_WINDOW_MS]. False only when the modem data is live, so no change could pass unseen.
 * - Voicemail: from [voicemail], the watch of the voicemail number.
 *
 * A value that cannot be known stays null, so the screen says not known and never "no change".
 *
 * @param slots The SIM slots that exist now.
 * @param forwarding The forwarding state of a SIM slot.
 * @param simCommands The SIMs of each "SIM command" incident that started from `fromMs` to `toMs`.
 * @param voicemail Whether the voicemail number of a slot changed lately.
 */
class SimServicesSource(
    private val slots: () -> List<SimSlot>,
    private val forwarding: (slot: Int) -> Boolean?,
    private val simCommands: suspend (fromMs: Long, toMs: Long) -> List<Set<SimSlot>>,
    private val voicemail: suspend (slot: Int, nowMs: Long) -> Boolean?,
) {
    /** The state of each SIM now. [modemLive] says that the modem data stream is live. */
    suspend fun read(nowMs: Long, modemLive: Boolean): List<SimServices> {
        val list = slots().filter { !it.isDevice }.distinct()
        if (list.isEmpty()) return emptyList()
        val commands = try {
            simCommands((nowMs - INCIDENT_WINDOW_MS).coerceAtLeast(0L), nowMs)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
        return list.map { sim ->
            val commandSeen = commands?.any { sim in it || SimSlot.DEVICE in it }
            SimServices(
                sim = sim,
                callForwarding = forwarding(sim.index),
                simAppsChanged = when {
                    commandSeen == true -> true
                    commandSeen == false && modemLive -> false
                    else -> null
                },
                voicemailChanged = try {
                    voicemail(sim.index, nowMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    null
                },
            )
        }
    }

    companion object {
        /** How far back a SIM command counts as a change of the SIM apps: 30 days. */
        const val INCIDENT_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}
