package dev.nightjar.mast.research.qmi

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.research.livelog.data.IdentifierMasker
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** One QMI message of the catalogue. Only a [readOnly] message can be sent while writes are locked. */
data class QmiMessage(
    val id: Int,
    val name: String,
    val readOnly: Boolean,
    /** The TLVs that the modem needs in the request. Without them it answers MISSING_ARGUMENT. */
    val mandatory: List<MandatoryTlv> = emptyList(),
    /** A short note for a modem error of this message, by error code. */
    val errorHints: Map<Int, String> = emptyMap(),
)

/** One value of a TLV that has a fixed list of values. */
data class TlvOption(val value: Int, val label: String)

/**
 * A TLV that a request needs. [size] is the value length in bytes. A TLV with [options] is a pick from the
 * list: the value is the option, little endian in [size] bytes.
 */
data class MandatoryTlv(val type: Int, val name: String, val size: Int, val options: List<TlvOption> = emptyList()) {
    /** The value bytes of [option], as hex text. */
    fun hexOf(option: TlvOption): String =
        (0 until size).joinToString(" ") { i -> "%02X".format(Locale.ROOT, (option.value ushr (8 * i)) and 0xFF) }
}

/** One QMI service of the catalogue. */
data class QmiService(val id: Int, val name: String, val title: String, val messages: List<QmiMessage>)

/** One TLV: type byte and value bytes. */
class Tlv(val type: Int, val value: ByteArray) {
    init {
        require(type in 0..MAX_TYPE) { "A TLV type is one byte." }
        require(value.size <= MAX_VALUE) { "A TLV value is at most $MAX_VALUE bytes." }
    }

    override fun equals(other: Any?): Boolean = other is Tlv && type == other.type && value.contentEquals(other.value)

    override fun hashCode(): Int = type * 31 + value.contentHashCode()

    companion object {
        const val MAX_TYPE: Int = 0xFF
        const val MAX_VALUE: Int = 0xFFFF
    }
}

/**
 * Sends one QMI request through the bridge and returns the TLV bytes of the response message.
 * The bridge client binds it. The console sends only messages that the catalogue marks read-only
 * through it. A message that changes the modem goes through [QmiWriteClient].
 */
interface QmiClient {
    suspend fun request(service: Int, messageId: Int, tlvs: List<Tlv>): ByteArray
}

/** A read that the bridge refused. Nothing was sent to the modem. [reason] says why. */
class QmiRefusedException(val reason: QmiRefusal, detail: String) : java.io.IOException("refused: $detail")

/** Why a QMI message was not sent or not accepted. Nothing changed in the modem. */
enum class QmiRefusal {
    /** The one hard ban of the bridge: a message that can write the IMEI. */
    HARD_BAN,

    /** Research mode is off. */
    LOCKED,

    /** The message is not on the read list of the bridge, or the bridge does not allow these TLVs. */
    NOT_ALLOWED,

    /** The bridge runs another modem read. It sent nothing. */
    BUSY,
}

/**
 * The TLVs of a response that hold a device or SIM identifier whole: the phone number and the IMSI of
 * DMS GetMsisdn, the ESN, IMEI and MEID of DMS GetIds. The digit-run mask of [IdentifierMasker] does not
 * cover them: an ESN is 8 hex characters and a MEID has letters, so neither makes a long digit run.
 * Without "Show identifiers" the console hides every byte of these TLVs.
 */
object QmiIdentifierTlvs {
    private const val SERVICE_DMS = 2

    /** The TLV types to hide whole for a response to [messageId] of [service]. Empty when none. */
    fun of(service: Int, messageId: Int): Set<Int> = when {
        service == SERVICE_DMS && messageId == MSG_GET_MSISDN -> setOf(0x01, 0x10)
        service == SERVICE_DMS && messageId == MSG_GET_IDS -> setOf(0x10, 0x11, 0x12)
        else -> emptySet()
    }

    private const val MSG_GET_MSISDN = 0x0024
    private const val MSG_GET_IDS = 0x0025
}

/** The result of one QMI write. [bytes] are the response TLVs. */
sealed interface QmiWriteResult {
    /** The modem answered with success. */
    class Answered(val bytes: ByteArray) : QmiWriteResult

    /** The modem answered with an error. [bytes] are the response TLVs, with the result TLV. */
    class ModemError(val bytes: ByteArray) : QmiWriteResult

    /** The bridge refused the message. */
    data class Refused(val reason: QmiRefusal) : QmiWriteResult

    /** The message did not leave the app. Nothing changed. */
    data class NotSent(val detail: String) : QmiWriteResult

    /** No answer came. The modem may have applied the message. */
    data object OutcomeUnknown : QmiWriteResult
}

/**
 * Sends one QMI message that changes the modem, as a research write: one journal record, no
 * revert, not part of Restore everything. The app binds it. [tlvs] are the encoded request TLVs.
 */
interface QmiWriteClient {
    suspend fun write(service: Int, messageId: Int, tlvs: ByteArray): QmiWriteResult
}

/** Reads the bundled catalogue `assets/qmi/catalogue.json`. */
@Singleton
class QmiCatalogue internal constructor(private val load: () -> String?) {
    @Inject
    constructor(@ApplicationContext context: Context) : this({
        runCatching { context.assets.open(ASSET).bufferedReader().use { it.readText() } }.getOrNull()
    })

    /** The services, in catalogue order. Empty when the file cannot be read. */
    val services: List<QmiService> by lazy { load()?.let(::parse).orEmpty() }

    fun message(service: Int, messageId: Int): QmiMessage? =
        services.firstOrNull { it.id == service }?.messages?.firstOrNull { it.id == messageId }

    companion object {
        const val ASSET: String = "qmi/catalogue.json"

        /** Parses catalogue JSON. A bad entry is skipped; bad JSON gives an empty list. */
        fun parse(json: String): List<QmiService> = try {
            val services = JSONObject(json).optJSONArray("services") ?: return emptyList()
            (0 until services.length()).mapNotNull { i ->
                val s = services.optJSONObject(i) ?: return@mapNotNull null
                val id = s.optInt("id", -1).takeIf { it in 0..MAX_SERVICE } ?: return@mapNotNull null
                val name = s.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val list = s.optJSONArray("messages")
                val messages = (0 until (list?.length() ?: 0)).mapNotNull { j ->
                    val m = list?.optJSONObject(j) ?: return@mapNotNull null
                    val mid = m.optInt("id", -1).takeIf { it in 0..MAX_MESSAGE } ?: return@mapNotNull null
                    val mname = m.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    QmiMessage(mid, mname, m.optBoolean("readOnly", false), mandatoryOf(m), hintsOf(m))
                }.distinctBy { it.id }
                QmiService(id, name, s.optString("title", name), messages)
            }.distinctBy { it.id }
        } catch (_: JSONException) {
            emptyList()
        }

        private fun mandatoryOf(message: JSONObject): List<MandatoryTlv> {
            val list = message.optJSONArray("mandatoryTlvs") ?: return emptyList()
            return (0 until list.length()).mapNotNull { i ->
                val t = list.optJSONObject(i) ?: return@mapNotNull null
                val type = t.optInt("type", -1).takeIf { it in 0..Tlv.MAX_TYPE } ?: return@mapNotNull null
                val size = t.optInt("size", -1).takeIf { it in 1..MAX_TLV_SIZE } ?: return@mapNotNull null
                val options = t.optJSONArray("options")?.let { o ->
                    (0 until o.length()).mapNotNull { k ->
                        val item = o.optJSONObject(k) ?: return@mapNotNull null
                        val label = item.optString("label").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        TlvOption(item.optInt("value", -1).takeIf { it >= 0 } ?: return@mapNotNull null, label)
                    }
                }.orEmpty()
                MandatoryTlv(type, t.optString("name", "").ifBlank { "0x%02X".format(Locale.ROOT, type) }, size, options)
            }.distinctBy { it.type }
        }

        private fun hintsOf(message: JSONObject): Map<Int, String> {
            val list = message.optJSONArray("errorHints") ?: return emptyMap()
            return (0 until list.length()).mapNotNull { i ->
                val h = list.optJSONObject(i) ?: return@mapNotNull null
                val text = h.optString("text").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                (h.optInt("error", -1).takeIf { it >= 0 } ?: return@mapNotNull null) to text
            }.toMap()
        }

        private const val MAX_TLV_SIZE = 8
        private const val MAX_SERVICE = 0xFF
        private const val MAX_MESSAGE = 0xFFFF
    }
}

/** One decoded response TLV, ready to show. */
data class ShownTlv(val type: Int, val length: Int, val hex: String, val text: String?, val note: String?)

/** The decoded response. [problem] is set when the bytes do not parse as TLVs. */
data class DecodedResponse(val tlvs: List<ShownTlv>, val rawHex: String, val problem: Boolean)

/** Parses and formats QMI TLV payloads. Every length is checked; bad input never crashes. */
object QmiTlvCodec {
    /** The result TLV of every QMI response. */
    const val RESULT_TYPE: Int = 0x02

    /** Encodes TLVs: type u8, length u16 little endian, value. */
    fun encode(tlvs: List<Tlv>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        tlvs.forEach { tlv ->
            out.write(tlv.type)
            out.write(tlv.value.size and 0xFF)
            out.write(tlv.value.size ushr 8)
            out.write(tlv.value)
        }
        return out.toByteArray()
    }

    /** Parses TLVs. Null when a length runs past the end. */
    fun parse(bytes: ByteArray): List<Tlv>? {
        val out = ArrayList<Tlv>()
        var i = 0
        while (i < bytes.size) {
            if (bytes.size - i < HEADER) return null
            val type = bytes[i].toInt() and 0xFF
            val length = (bytes[i + 1].toInt() and 0xFF) or ((bytes[i + 2].toInt() and 0xFF) shl 8)
            val start = i + HEADER
            if (bytes.size - start < length) return null
            out += Tlv(type, bytes.copyOfRange(start, start + length))
            i = start + length
        }
        return out
    }

    /**
     * Decodes a response for display. Identifiers are masked unless [reveal]: digit runs in the
     * text form and in the hex form (BCD), and the hex bytes behind masked text characters.
     */
    fun decode(bytes: ByteArray, reveal: Boolean, identifierTlvs: Set<Int> = emptySet()): DecodedResponse {
        val tlvs = parse(bytes)
        // Digit runs are looked for inside each TLV value, so a run of header and length bytes is not
        // read as a number. A buffer that does not parse is masked as one value.
        val hidden = if (reveal) null else valueMaskedBytes(bytes, tlvs) + wholeTlvBytes(bytes, tlvs, identifierTlvs)
        val raw = hex(bytes, hidden)
        if (tlvs == null) return DecodedResponse(emptyList(), raw, problem = true)
        return DecodedResponse(tlvs.map { show(it, reveal, it.type in identifierTlvs) }, raw, problem = false)
    }

    /** The digit-run positions of each TLV value in [bytes], or of the whole buffer when [tlvs] is null. */
    private fun valueMaskedBytes(bytes: ByteArray, tlvs: List<Tlv>?): Set<Int> {
        if (tlvs == null) return maskedBytes(bytes)
        val hidden = HashSet<Int>()
        var position = 0
        for (tlv in tlvs) {
            val start = position + HEADER
            maskedBytes(tlv.value).forEach { hidden += start + it }
            position = start + tlv.value.size
        }
        return hidden.filterTo(HashSet()) { it < bytes.size }
    }

    /** The byte positions of the values of the [types] TLVs in [bytes], found with the same layout as [parse]. */
    private fun wholeTlvBytes(bytes: ByteArray, tlvs: List<Tlv>?, types: Set<Int>): Set<Int> {
        if (tlvs == null || types.isEmpty()) return emptySet()
        val hidden = HashSet<Int>()
        var position = 0
        for (tlv in tlvs) {
            val start = position + HEADER
            if (tlv.type in types) for (i in start until start + tlv.value.size) hidden += i
            position = start + tlv.value.size
        }
        return hidden.filterTo(HashSet()) { it < bytes.size }
    }

    /** Hex text, two characters per byte, to bytes. Spaces are allowed. Null for bad text. */
    fun parseHex(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }.removePrefix("0x").removePrefix("0X")
        if (clean.length % 2 != 0 || clean.length / 2 > Tlv.MAX_VALUE) return null
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toIntOrNull(HEX)?.toByte() ?: return null
        }
    }

    private fun show(tlv: Tlv, reveal: Boolean, whole: Boolean = false): ShownTlv {
        if (whole && !reveal) {
            val hidden = tlv.value.indices.toSet()
            val text = ascii(tlv.value)?.let { IdentifierMasker.MASK_CHAR.toString().repeat(it.length) }
            return ShownTlv(tlv.type, tlv.value.size, hex(tlv.value, hidden), text, note(tlv))
        }
        val text = ascii(tlv.value)?.let { if (reveal) it else IdentifierMasker.mask(it) }
        val masked = if (reveal) null else maskedBytes(tlv.value)
        return ShownTlv(tlv.type, tlv.value.size, hex(tlv.value, masked), text, note(tlv))
    }

    /** "success" or "failure:N" for the result TLV. */
    private fun note(tlv: Tlv): String? {
        if (tlv.type != RESULT_TYPE || tlv.value.size != RESULT_SIZE) return null
        val result = (tlv.value[0].toInt() and 0xFF) or ((tlv.value[1].toInt() and 0xFF) shl 8)
        val error = (tlv.value[2].toInt() and 0xFF) or ((tlv.value[3].toInt() and 0xFF) shl 8)
        return if (result == 0) "success" else "failure:$error"
    }

    /** The text form when every byte is printable ASCII (a trailing NUL is allowed). */
    private fun ascii(value: ByteArray): String? {
        val body = if (value.isNotEmpty() && value.last() == 0.toByte()) value.copyOf(value.size - 1) else value
        if (body.size < MIN_TEXT || body.any { (it.toInt() and 0xFF) !in PRINTABLE }) return null
        return String(body, Charsets.US_ASCII)
    }

    /** The byte positions to hide: digit runs in ASCII, and BCD digit runs in the nibbles. */
    private fun maskedBytes(value: ByteArray): Set<Int> {
        val hidden = HashSet<Int>()
        val asText = String(CharArray(value.size) { i -> (value[i].toInt() and 0xFF).let { if (it in PRINTABLE) it.toChar() else ' ' } })
        IdentifierMasker.mask(asText).forEachIndexed { i, c -> if (c == IdentifierMasker.MASK_CHAR) hidden += i }
        val nibbles = value.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
        IdentifierMasker.mask(nibbles).forEachIndexed { i, c -> if (c == IdentifierMasker.MASK_CHAR) hidden += i / 2 }
        return hidden
    }

    private fun hex(bytes: ByteArray, hidden: Set<Int>?): String =
        bytes.indices.joinToString(" ") { i ->
            if (hidden != null && i in hidden) "••" else "%02X".format(Locale.ROOT, bytes[i].toInt() and 0xFF)
        }

    private const val HEADER = 3
    private const val RESULT_SIZE = 4
    private const val MIN_TEXT = 2
    private const val HEX = 16
    private val PRINTABLE = 0x20..0x7E
}

/** The QMI console sources. Until the bridge client binds the clients, the console says "Not available yet". */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class QmiSourcesModule {
    @BindsOptionalOf
    abstract fun client(): QmiClient

    @BindsOptionalOf
    abstract fun writeClient(): QmiWriteClient
}

/**
 * The QMI protocol error codes of the result TLV, with the names of libqmi (QmiProtocolError, without the
 * QMI_PROTOCOL_ERROR_ prefix). The modem sends them as a 16 bit number.
 */
object QmiErrors {
    private val NAMES: Map<Int, String> = mapOf(
        0x0000 to "NONE", 0x0001 to "MALFORMED_MSG", 0x0002 to "NO_MEMORY", 0x0003 to "INTERNAL",
        0x0004 to "ABORTED", 0x0005 to "CLIENT_IDS_EXHAUSTED", 0x0006 to "UNABORTABLE_TRANSACTION",
        0x0007 to "INVALID_CLIENT_ID", 0x0008 to "NO_THRESHOLDS", 0x0009 to "INVALID_HANDLE",
        0x000A to "INVALID_PROFILE", 0x000B to "INVALID_PIN_ID", 0x000C to "INCORRECT_PIN",
        0x000D to "NO_NETWORK_FOUND", 0x000E to "CALL_FAILED", 0x000F to "OUT_OF_CALL",
        0x0010 to "NOT_PROVISIONED", 0x0011 to "MISSING_ARG", 0x0013 to "ARG_TOO_LONG",
        0x0016 to "INVALID_TX_ID", 0x0017 to "DEVICE_IN_USE", 0x0018 to "OP_NETWORK_UNSUPPORTED",
        0x0019 to "OP_DEVICE_UNSUPPORTED", 0x001A to "NO_EFFECT", 0x001B to "NO_FREE_PROFILE",
        0x001C to "INVALID_PDP_TYPE", 0x001D to "INVALID_TECH_PREF", 0x001E to "INVALID_PROFILE_TYPE",
        0x001F to "INVALID_SERVICE_TYPE", 0x0020 to "INVALID_REGISTER_ACTION",
        0x0021 to "INVALID_PS_ATTACH_ACTION", 0x0022 to "AUTHENTICATION_FAILED", 0x0023 to "PIN_BLOCKED",
        0x0024 to "PIN_PERM_BLOCKED", 0x0025 to "SIM_NOT_INITIALIZED", 0x0026 to "MAX_QOS_REQUESTS_IN_USE",
        0x0027 to "INCORRECT_FLOW_FILTER", 0x0028 to "NETWORK_QOS_UNAWARE", 0x0029 to "INVALID_QOS_ID",
        0x002A to "REQUESTED_NUM_UNSUPPORTED", 0x002B to "INTERFACE_NOT_FOUND", 0x002C to "FLOW_SUSPENDED",
        0x002D to "INVALID_DATA_FORMAT", 0x002E to "GENERAL", 0x002F to "UNKNOWN", 0x0030 to "INVALID_ARG",
        0x0031 to "INVALID_INDEX", 0x0032 to "NO_ENTRY", 0x0033 to "DEVICE_STORAGE_FULL",
        0x0034 to "DEVICE_NOT_READY", 0x0035 to "NETWORK_NOT_READY", 0x0036 to "WMS_CAUSE_CODE",
        0x0037 to "WMS_MESSAGE_NOT_SENT", 0x0038 to "WMS_MESSAGE_DELIVERY_FAILURE",
        0x0039 to "WMS_INVALID_MESSAGE_ID", 0x003A to "WMS_ENCODING", 0x003B to "AUTHENTICATION_LOCK",
        0x003C to "INVALID_TRANSITION", 0x003D to "NOT_MCAST_INTERFACE", 0x003E to "MAX_MCAST_REQUESTS_IN_USE",
        0x003F to "INVALID_MCAST_HANDLE", 0x0040 to "INVALID_IP_FAMILY_PREF", 0x0041 to "SESSION_INACTIVE",
        0x0042 to "SESSION_INVALID", 0x0043 to "SESSION_OWNERSHIP", 0x0044 to "INSUFFICIENT_RESOURCES",
        0x0045 to "DISABLED", 0x0046 to "INVALID_OPERATION", 0x0047 to "INVALID_QMI_CMD",
        0x0048 to "WMS_TPDU_TYPE", 0x0049 to "WMS_SMSC_ADDR", 0x004A to "INFO_UNAVAILABLE",
        0x004B to "SEGMENT_TOO_LONG", 0x004C to "SEGMENT_ORDER", 0x004D to "BUNDLING_NOT_SUPPORTED",
        0x004F to "POLICY_MISMATCH", 0x0050 to "SIM_FILE_NOT_FOUND", 0x0051 to "EXTENDED_INTERNAL",
        0x0052 to "ACCESS_DENIED", 0x0053 to "HARDWARE_RESTRICTED", 0x0054 to "ACK_NOT_SENT",
        0x0055 to "INJECT_TIMEOUT",
    )

    /** The libqmi name of [code], or null when the code is not in the table. */
    fun name(code: Int): String? = NAMES[code]

    /** "QMI_ERR_NOT_PROVISIONED (0x10)", or "Unknown (0x1234)" for a code outside the table. */
    fun label(code: Int): String {
        val hex = "0x%X".format(Locale.ROOT, code)
        return NAMES[code]?.let { "QMI_ERR_$it ($hex)" } ?: "Unknown ($hex)"
    }

    /** The codes of the table. */
    val codes: Set<Int> get() = NAMES.keys
}
