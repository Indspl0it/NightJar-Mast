package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfig
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import nightjar.contract.v1.WriteRequest
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The software modem configurations over the root bridge, through the persistent device
 * configuration service of the modem (service 36).
 *
 * - Reads use the read-only modem request command. The bridge waits for the indication that
 *   carries the data and returns its TLVs; a failure comes back as the result TLV only.
 * - [select] goes only through the bridge guarded writer (`WriteRequest` with the selection
 *   message). The writer checks the expected previous configuration, selects and activates the
 *   new one (activation can restart the modem) and reads the active configuration back. The
 *   writer accepts the change only while research mode is on.
 * - [revertSelection] reads the active configuration and selects the previous one with the
 *   active one as the expected previous value.
 *
 * The TLV layout follows the libqmi definitions of the service. It was not checked on a device.
 */
class BridgeModemConfigProvider(
    private val commands: BridgeCommands,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) : ModemConfigProvider {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = setOf(CapabilityId(SELECT_CAPABILITY)),
    )

    override suspend fun configs(): DeviceReadResult<List<ModemConfig>> {
        val listed = when (val tlvs = request(MSG_LIST_CONFIGS, tlv(LIST_CONFIG_TYPE_TLV, u32le(SOFTWARE)))) {
            is Answer.Data -> parseConfigs(tlvs.tlvs) ?: return DeviceReadResult.Failed("bad configuration list")
            is Answer.Unsupported -> return DeviceReadResult.Unsupported
            is Answer.Error -> return DeviceReadResult.Failed(tlvs.error)
        }
        // The description and version are extra: a configuration whose info read fails stays in the list.
        return DeviceReadResult.Known(listed.map { id -> info(id) })
    }

    override suspend fun activeConfig(): DeviceReadResult<ModemConfigId?> =
        when (val answer = request(MSG_GET_SELECTED_CONFIG, tlv(CONFIG_TYPE_TLV, u32le(SOFTWARE)))) {
            is Answer.Data -> {
                val value = answer.tlvs[ACTIVE_ID_TLV]
                if (value == null) {
                    DeviceReadResult.Known(null)
                } else {
                    prefixed(value)?.let(ModemConfigId::ofBytes)?.let { DeviceReadResult.Known(it) }
                        ?: DeviceReadResult.Failed("bad active configuration")
                }
            }
            is Answer.Unsupported -> DeviceReadResult.Unsupported
            is Answer.Error -> DeviceReadResult.Failed(answer.error)
        }

    override suspend fun select(
        id: ModemConfigId,
        expectedPrevious: ModemConfigId?,
        txn: TxnId,
    ): ControlResult {
        if (txn.value == 0L) return ControlResult.Refused(RefuseReason.NO_TXN, "the change has no journal transaction")
        val request = WriteRequest(
            txn_id = txn.value,
            action_id = ACTION_ID,
            qmi_msg = WriteRequest.QmiMessage(service = SERVICE, msg_id = MSG_SET_SELECTED_CONFIG),
            nightjar_contract_v1_bytes = tlv(TYPE_WITH_ID_TLV, typeWithId(id)).toByteString(),
            prev_bytes = expectedPrevious?.bytes()?.toByteString(),
            any = if (expectedPrevious == null) true else null,
        )
        return when (val reply = commands.write(request, writeTimeoutMs)) {
            is BridgeReply.Answered -> BridgeNvStore.resultOf(reply.value)
            is BridgeReply.NotSent -> BridgeNvStore.notSent(reply.reason)
            // The change may have happened: the caller reads the configuration back.
            is BridgeReply.Unknown -> throw IOException("no answer to the configuration change: ${reply.reason}")
        }
    }

    override suspend fun revertSelection(previous: ModemConfigId, txn: TxnId): ControlResult = when (val active = activeConfig()) {
        is DeviceReadResult.Known -> {
            val now = active.value
            when {
                now == previous -> ControlResult.Done(previous.bytes())
                now == null -> ControlResult.Failed("the modem reports no active configuration")
                else -> select(previous, now, txn)
            }
        }
        DeviceReadResult.Unsupported -> ControlResult.Unsupported
        is DeviceReadResult.Failed -> ControlResult.Failed("the active configuration cannot be read: ${active.error}")
    }

    /** The configuration [id] with its description and version, or without them when the read fails. */
    private suspend fun info(id: ModemConfigId): ModemConfig {
        val answer = request(MSG_GET_CONFIG_INFO, tlv(TYPE_WITH_ID_TLV, typeWithId(id)))
        val tlvs = (answer as? Answer.Data)?.tlvs ?: return ModemConfig(id, description = "", version = null)
        val description = tlvs[DESCRIPTION_TLV]?.let(::prefixed)?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val version = tlvs[VERSION_TLV]?.takeIf { it.size == U32_BYTES }?.let { u32(it, 0) }
        return ModemConfig(id, description, version)
    }

    /** One read request and its answer. */
    private suspend fun request(msgId: Int, tlvs: ByteArray): Answer =
        when (val outcome = commands.qmiRequest(SERVICE, msgId, tlvs, readTimeoutMs)) {
            is CommandOutcome.Success -> {
                val parsed = parseTlvs(outcome.payload) ?: return Answer.Error("bad answer")
                val result = parsed[RESULT_TLV]
                when {
                    result == null -> Answer.Data(parsed)
                    result.size != RESULT_BYTES -> Answer.Error("bad result")
                    u16(result, 0) == 0 -> Answer.Data(parsed)
                    else -> Answer.Error("modem error ${u16(result, 2)}")
                }
            }
            CommandOutcome.Unsupported -> Answer.Unsupported
            is CommandOutcome.Failed -> Answer.Error(outcome.error)
            is CommandOutcome.Refused -> Answer.Error(outcome.detail)
            CommandOutcome.Timeout -> Answer.Error("timeout")
        }

    private sealed interface Answer {
        class Data(val tlvs: Map<Int, ByteArray>) : Answer
        data object Unsupported : Answer
        data class Error(val error: String) : Answer
    }

    companion object {
        /** The plug-in ID of this provider. */
        const val ID: String = "bridge_modem_configs"

        /** The action name that the bridge mutation log records for these changes. */
        const val ACTION_ID: String = "pdc_mcfg_selection"

        /** The capability that this provider supplies. */
        const val SELECT_CAPABILITY: String = "ctl.pdc.select"

        /** The bridge change time limit: the change, the activation, a modem restart and the read-back. */
        const val WRITE_TIMEOUT_MS: Long = 90_000L

        /** The time limit of one read. */
        const val READ_TIMEOUT_MS: Long = 5_000L

        /** The persistent device configuration service. */
        const val SERVICE: Int = 36

        const val MSG_GET_SELECTED_CONFIG: Int = 0x22
        const val MSG_SET_SELECTED_CONFIG: Int = 0x23
        const val MSG_LIST_CONFIGS: Int = 0x24
        const val MSG_GET_CONFIG_INFO: Int = 0x28

        private const val CONFIG_TYPE_TLV = 0x01
        private const val TYPE_WITH_ID_TLV = 0x01
        private const val RESULT_TLV = 0x02
        private const val LIST_CONFIG_TYPE_TLV = 0x11
        private const val ACTIVE_ID_TLV = 0x11
        private const val CONFIGS_TLV = 0x11
        private const val DESCRIPTION_TLV = 0x12
        private const val VERSION_TLV = 0x13
        private const val SOFTWARE = 1L
        private const val RESULT_BYTES = 4
        private const val U32_BYTES = 4
        private const val TLV_HEADER = 3
        private const val BYTE_MASK = 0xFF
        private const val BYTE_BITS = 8

        /** One TLV: type, little-endian 16-bit length, value. */
        internal fun tlv(type: Int, value: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(TLV_HEADER + value.size)
            out.write(type)
            out.write(value.size and BYTE_MASK)
            out.write((value.size shr BYTE_BITS) and BYTE_MASK)
            out.write(value)
            return out.toByteArray()
        }

        /** The type-with-ID value of a software configuration: type (32-bit), ID length, ID. */
        internal fun typeWithId(id: ModemConfigId): ByteArray {
            val bytes = id.bytes()
            return u32le(SOFTWARE) + byteArrayOf(bytes.size.toByte()) + bytes
        }

        /**
         * The TLVs of an encoded area, by type, or null when the area is not exactly a list of
         * whole TLVs or a type comes two times.
         */
        internal fun parseTlvs(area: ByteArray): Map<Int, ByteArray>? {
            val out = LinkedHashMap<Int, ByteArray>()
            var at = 0
            while (at < area.size) {
                if (area.size - at < TLV_HEADER) return null
                val type = area[at].toInt() and BYTE_MASK
                val len = u16(area, at + 1)
                at += TLV_HEADER
                if (area.size - at < len) return null
                if (out.put(type, area.copyOfRange(at, at + len)) != null) return null
                at += len
            }
            return out
        }

        /**
         * The software configuration IDs of a list indication. A missing list is empty. Null when the
         * list does not hold exactly its counted entries. Entries of another type are left out.
         */
        internal fun parseConfigs(tlvs: Map<Int, ByteArray>): List<ModemConfigId>? {
            val value = tlvs[CONFIGS_TLV] ?: return emptyList()
            if (value.isEmpty()) return null
            val count = value[0].toInt() and BYTE_MASK
            val out = ArrayList<ModemConfigId>(count)
            var at = 1
            repeat(count) {
                if (value.size - at < U32_BYTES + 1) return null
                val type = u32(value, at)
                val len = value[at + U32_BYTES].toInt() and BYTE_MASK
                at += U32_BYTES + 1
                if (len == 0 || value.size - at < len) return null
                val id = ModemConfigId.ofBytes(value.copyOfRange(at, at + len)) ?: return null
                if (type == SOFTWARE) out += id
                at += len
            }
            return if (at == value.size) out else null
        }

        /** A length-prefixed byte string that fills the whole value, or null. */
        internal fun prefixed(value: ByteArray): ByteArray? {
            if (value.isEmpty()) return null
            val len = value[0].toInt() and BYTE_MASK
            return if (value.size == len + 1) value.copyOfRange(1, value.size) else null
        }

        private fun u32le(value: Long): ByteArray =
            ByteArray(U32_BYTES) { i -> ((value shr (BYTE_BITS * i)) and BYTE_MASK.toLong()).toByte() }

        private fun u16(bytes: ByteArray, at: Int): Int =
            (bytes[at].toInt() and BYTE_MASK) or ((bytes[at + 1].toInt() and BYTE_MASK) shl BYTE_BITS)

        private fun u32(bytes: ByteArray, at: Int): Long {
            var value = 0L
            for (i in 0 until U32_BYTES) value = value or ((bytes[at + i].toLong() and BYTE_MASK.toLong()) shl (BYTE_BITS * i))
            return value
        }
    }
}
