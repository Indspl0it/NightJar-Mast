package dev.nightjar.mast.app.wiring.enforcement

import dev.nightjar.mast.backend.bridgeclient.command.BridgeMcfgDefaults
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.CarrierDefault
import dev.nightjar.mast.enforcement.actions.nv_knob_explorer.CarrierDefaults
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The carrier default of a modem file, from the carrier configuration image of the active modem
 * configuration.
 *
 * The active configuration comes from the persistent device configuration service. The bridge finds
 * its image below the image folders of the device profile and returns what the image sets for the
 * file. A phone whose profile has no image folder, a configuration without a matching image, and
 * every failed read give [CarrierDefault.Unknown] with a short reason key. Nothing is ever guessed.
 *
 * The explorer asks once for each file, so two short caches keep the load low:
 * - The active configuration is read at most once in [ACTIVE_TTL_MS].
 * - A failure that holds for the whole configuration (no image folder, no matching image, an image
 *   that is not valid or not unique) is remembered for [FAILURE_TTL_MS] for that configuration, so
 *   a list of files does not repeat a scan that found nothing.
 *
 * @param configs The modem configuration service.
 * @param lookup Asks the bridge for the default of one file of the configuration with the given ID
 *   and other names (description text, version number).
 * @param nowMs The clock in milliseconds. Only differences are used.
 */
class BridgeCarrierDefaults(
    private val configs: ModemConfigProvider,
    private val lookup: suspend (id: ByteArray, altIds: List<ByteArray>, path: String) -> CommandOutcome,
    private val nowMs: () -> Long,
) : CarrierDefaults {
    private class Active(val id: ModemConfigId, val alts: List<ByteArray>, val atMs: Long)

    private class Failure(val reason: String, val atMs: Long)

    private val lock = Mutex()
    private var active: Active? = null
    private val failures = HashMap<String, Failure>()

    override suspend fun defaultOf(path: String): CarrierDefault {
        val active = activeConfig() ?: return CarrierDefault.Unknown(NO_ACTIVE)
        val id = active.id
        remembered(id)?.let { return CarrierDefault.Unknown(it) }
        val outcome = lookup(id.bytes(), active.alts, path)
        val defaults = BridgeMcfgDefaults.of(outcome)
        if (defaults == null) {
            val reason = BridgeMcfgDefaults.reasonOf(outcome)
            if (reason in CONFIGURATION_WIDE) remember(id, reason)
            return CarrierDefault.Unknown(reason)
        }
        if (!defaults.values.containsKey(path)) return CarrierDefault.Unknown(NO_ANSWER)
        val value = defaults.values[path] ?: return CarrierDefault.NotSet
        return CarrierDefault.Value(value)
    }

    private suspend fun activeConfig(): Active? = lock.withLock {
        val now = nowMs()
        active?.takeIf { now - it.atMs in 0 until ACTIVE_TTL_MS }?.let { return it }
        val id = (configs.activeConfig() as? DeviceReadResult.Known)?.value
        active = id?.let { Active(it, otherNames(it), now) }
        active
    }

    /**
     * The description and the version number of the configuration, as the service lists them. The
     * image carries its name and its version number, and the bridge matches the image by any of
     * them. A failed list gives no other names: the ID alone is still tried.
     */
    private suspend fun otherNames(id: ModemConfigId): List<ByteArray> {
        val listed = (configs.configs() as? DeviceReadResult.Known)?.value?.firstOrNull { it.id == id }
            ?: return emptyList()
        val names = ArrayList<ByteArray>(2)
        listed.description.toByteArray(Charsets.UTF_8).takeIf { it.size in 1..MAX_NAME_BYTES }?.let(names::add)
        listed.version?.takeIf { it in 0..UINT_MAX }?.let { version ->
            names += ByteArray(VERSION_BYTES) { index -> (version shr (index * BYTE_BITS)).toByte() }
        }
        return names
    }

    private suspend fun remembered(id: ModemConfigId): String? = lock.withLock {
        val failure = failures[id.hex] ?: return null
        if (nowMs() - failure.atMs in 0 until FAILURE_TTL_MS) return failure.reason
        failures.remove(id.hex)
        null
    }

    private suspend fun remember(id: ModemConfigId, reason: String) = lock.withLock {
        if (failures.size >= MAX_REMEMBERED) failures.clear()
        failures[id.hex] = Failure(reason, nowMs())
    }

    companion object {
        const val NO_ACTIVE: String = "no_active_config"
        const val NO_ANSWER: String = "lookup_no_answer"
        const val ACTIVE_TTL_MS: Long = 30_000L
        const val FAILURE_TTL_MS: Long = 60_000L
        private const val MAX_REMEMBERED = 16
        private const val MAX_NAME_BYTES = 255
        private const val VERSION_BYTES = 4
        private const val BYTE_BITS = 8
        private const val UINT_MAX = 0xFFFFFFFFL
        private val CONFIGURATION_WIDE = setOf(
            "no_image_folder",
            "image_not_found",
            "image_not_valid",
            "image_ambiguous",
        )
    }
}
