package dev.nightjar.mast.enforcement.actions.network_hint_policy

import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The network hints: for each network (PLMN `mcc-mnc`), the network types that it says it no
 * longer runs, and the network that each SIM is registered on now.
 *
 * - A disallowed network type hint event replaces the hint of its network. Only 2G (GSM) and 3G
 *   (UMTS) count: the action never blocks LTE or NR.
 * - A serving, registered cell event sets the network of its SIM.
 * - The hints are kept on disk ([HintStore]) and read at the first use, so a restart keeps them.
 */
class NetworkHints(private val store: HintStore) {
    private val hints = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val registered = MutableStateFlow<Map<Int, String>>(emptyMap())
    @Volatile
    private var loaded = false

    /** The hinted bits of each network. */
    val byNetwork: StateFlow<Map<String, Long>> = hints.asStateFlow()

    /** The network of each SIM slot. */
    val networks: StateFlow<Map<Int, String>> = registered.asStateFlow()

    /** Reads the stored hints once. */
    suspend fun load() {
        if (loaded) return
        loaded = true
        val stored = store.load()
        hints.value = stored + hints.value
    }

    /** The bits to block on [slot] now: the hint of its network, or none. */
    fun wantedBits(slot: Int): Long {
        val network = registered.value[slot] ?: return 0L
        return hints.value[network] ?: 0L
    }

    /** Takes in one bus event. Returns true when the hints or a network changed. */
    suspend fun onEvent(event: NormalizedEvent): Boolean {
        event.disallowed_net_type_hint?.let { hint ->
            val network = plmnOf(hint.plmn_mcc, hint.plmn_mnc) ?: return false
            val bits = hint.net_types.fold(0L) { acc, type -> acc or bitsOf(type) }
            val next = if (bits == 0L) hints.value - network else hints.value + (network to bits)
            if (next == hints.value) return false
            hints.value = next
            store.save(next)
            return true
        }
        val cell = event.cell_observed ?: return false
        if (!cell.serving || !cell.registered || event.sim < 0) return false
        val key = cell.cell ?: return false
        val network = plmnOf(key.mcc, key.mnc) ?: return false
        if (registered.value[event.sim] == network) return false
        registered.value = registered.value + (event.sim to network)
        return true
    }

    companion object {
        private val MCC = Regex("^[0-9]{3}$")
        private val MNC = Regex("^[0-9]{2,3}$")

        /** `mcc-mnc`, or null when a part is not valid. */
        fun plmnOf(mcc: String, mnc: String): String? =
            if (MCC.matches(mcc) && MNC.matches(mnc)) "$mcc-$mnc" else null

        /** The bits of [type] that the action may block: 2G or 3G, else none. */
        fun bitsOf(type: NetType): Long = when (type) {
            NetType.NET_TYPE_GSM -> NetworkTypeBits.TWO_G
            NetType.NET_TYPE_UMTS -> NetworkTypeBits.THREE_G
            else -> 0L
        }
    }
}

/** Keeps the hints on disk. */
interface HintStore {
    /** The stored hints, or empty when none or not readable. */
    suspend fun load(): Map<String, Long>

    /** Stores [hints]. */
    suspend fun save(hints: Map<String, Long>)
}

/** [HintStore] in one text file: one line per network, `mcc-mnc <16 hex digits>`. */
class FileHintStore(private val file: File, private val io: CoroutineDispatcher) : HintStore {
    override suspend fun load(): Map<String, Long> = withContext(io) {
        try {
            if (!file.isFile) return@withContext emptyMap()
            file.readLines().mapNotNull { line ->
                val parts = line.trim().split(' ')
                val network = parts.getOrNull(0) ?: return@mapNotNull null
                val bits = NetworkTypeBits.fromHex(parts.getOrNull(1)) ?: return@mapNotNull null
                val (mcc, mnc) = network.split('-').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
                if (NetworkHints.plmnOf(mcc, mnc) == null) null else network to (bits and ALLOWED)
            }.filter { it.second != 0L }.toMap()
        } catch (_: IOException) {
            emptyMap()
        }
    }

    override suspend fun save(hints: Map<String, Long>) {
        withContext(io) {
            try {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(hints.entries.joinToString("") { "${it.key} ${NetworkTypeBits.toHex(it.value)}\n" })
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: IOException) {
                // The hints stay in memory; the next hint writes the file again.
            }
        }
    }

    private companion object {
        val ALLOWED: Long = NetworkTypeBits.TWO_G or NetworkTypeBits.THREE_G
    }
}
