package dev.nightjar.mast.store.export.pcap

import dev.nightjar.mast.core.api.service.platform.ExportBundle
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.core.api.service.platform.ExportedRawFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

/**
 * The counters of one PCAP conversion. They are complete when [PcapGsmtapFormat.write] returns.
 *
 * @property files QMDL files read.
 * @property lteRrc LTE RRC messages written.
 * @property lteNas plain LTE NAS messages written.
 * @property protectedNas security-protected NAS log packets not converted (their content can be encrypted).
 * @property nrNotConverted 5G NR log packets not converted (GSMTAP has no type for them).
 * @property unknownVersion LTE RRC log packets of a version that the decoder does not know.
 * @property unknownChannel LTE RRC messages on a channel number that the decoder does not know.
 * @property malformedPackets log packets shorter than their length fields.
 * @property tooLong messages longer than one pcap frame.
 * @property badCrcFrames HDLC frames with a bad CRC.
 * @property malformedFrames HDLC frames that are too short, too long or end in an escape.
 * @property truncated true when a file ended inside a frame.
 * @property identitiesMasked identity values masked (IMSI, IMEI, IMEISV), in NAS and in RRC.
 * @property pagingRemoved paging messages removed by the default redaction.
 * @property rrcRemovedUnmasked RRC messages removed because too many identities were found to mask them all.
 */
class PcapStats {
    var files: Int = 0
    var lteRrc: Long = 0
    var lteNas: Long = 0
    var protectedNas: Long = 0
    var nrNotConverted: Long = 0
    var unknownVersion: Long = 0
    var unknownChannel: Long = 0
    var malformedPackets: Long = 0
    var tooLong: Long = 0
    var badCrcFrames: Long = 0
    var malformedFrames: Long = 0
    var truncated: Boolean = false
    var identitiesMasked: Long = 0
    var pagingRemoved: Long = 0
    var rrcRemovedUnmasked: Long = 0

    /** The messages written. */
    val written: Long
        get() = lteRrc + lteNas
}

/**
 * Why the PCAP choice of the export sheet is off. The sheet shows the text of each reason.
 *
 * @property stringName the name of the reason's string in the export sheet strings of the incident
 *   screens (`strings_export.xml`). The sheet maps it to its own resource; the store module cannot
 *   reach the resources of a screen module.
 */
enum class PcapUnavailableReason(val stringName: String) {
    /** The modem log holds the radio messages encrypted ("Messages are encrypted in this phone's logs"). */
    ENCRYPTED_LOGS("export_pcap_encrypted_logs"),

    /** The phone gives no modem log: no root or no diagnostic port. */
    NO_MODEM_LOG("export_pcap_no_modem_log"),

    /** The tier is not known yet, so nothing proves that the messages are plain. */
    TIER_UNKNOWN("export_pcap_tier_unknown"),
}

/** Whether a PCAP export makes sense on this phone. */
sealed interface PcapAvailability {
    /** The modem log holds plain radio and network messages. */
    data object Available : PcapAvailability

    /** The PCAP choice is off for [reason]. */
    data class Unavailable(val reason: PcapUnavailableReason) : PcapAvailability

    companion object {
        /**
         * The availability for the data-source tier name [tier] (`T1` to `T5`, as the manifest records
         * it). Only T2 has plain messages in the modem log. An unknown tier is not available.
         */
        fun forTier(tier: String?): PcapAvailability = when (tier?.trim()?.uppercase()) {
            "T2" -> Available
            "T1", "T3" -> Unavailable(PcapUnavailableReason.ENCRYPTED_LOGS)
            "T4", "T5" -> Unavailable(PcapUnavailableReason.NO_MODEM_LOG)
            else -> Unavailable(PcapUnavailableReason.TIER_UNKNOWN)
        }
    }
}

/**
 * The PCAP export: the LTE RRC and plain LTE NAS messages of the QMDL files of a bundle, as GSMTAP
 * over UDP port 4729 in a classic pcap file that Wireshark opens with its GSMTAP dissector.
 *
 * - Only raw files whose path ends in `.qmdl` are read, in bundle order. Other raw files and the
 *   records are not part of a pcap.
 * - With redaction on (the default of every export request):
 *   - the IMSI, IMEI and IMEISV of plain NAS messages are masked, and each of these identities is
 *     masked again wherever it occurs in an RRC or NAS message ([NasIdentityMasker]);
 *   - paging messages are removed, because a paging record can name the IMSI of any phone in the cell;
 *   - when there are more identities than the masker keeps, RRC messages are removed, because they
 *     cannot all be masked.
 * - Security-protected NAS, 5G NR log packets, unknown versions and bad frames are counted in
 *   [PcapStats] and not written.
 *
 * The export sheet offers this format only when [PcapAvailability.forTier] gives
 * [PcapAvailability.Available]. A file with no convertible message is a valid pcap with no frames.
 *
 * Call [write] from an I/O dispatcher: it reads each QMDL file two times with redaction (first to
 * learn the identities, then to write) and one time without.
 */
class PcapGsmtapFormat @Inject constructor() : ExportFormat {
    override val id: String = FORMAT_ID
    override val mimeType: String = MIME_TYPE
    override val fileExtension: String = FILE_EXTENSION

    override suspend fun write(bundle: ExportBundle, sink: OutputStream) {
        write(bundle, sink, PcapStats())
    }

    /** Writes [bundle] to [sink] and fills [stats]. It does not close [sink]. */
    suspend fun write(bundle: ExportBundle, sink: OutputStream, stats: PcapStats) {
        val redact = bundle.request.redact
        val masker = NasIdentityMasker()
        if (redact) {
            val ignored = PcapStats()
            for (file in qmdlFiles(bundle)) {
                forEachMessage(file, ignored) { message ->
                    if (message.kind == OtaKind.LTE_NAS) masker.learn(message.pdu, message.uplink)
                }
            }
        }
        val writer = GsmtapPcapWriter(sink)
        writer.writeHeader()
        for (file in qmdlFiles(bundle)) {
            stats.files++
            forEachMessage(file, stats) { message ->
                if (redact && !redactInPlace(message, masker, stats)) return@forEachMessage
                if (!writer.fits(message)) {
                    stats.tooLong++
                    return@forEachMessage
                }
                writer.writeFrame(message)
                when (message.kind) {
                    OtaKind.LTE_RRC -> stats.lteRrc++
                    OtaKind.LTE_NAS -> stats.lteNas++
                }
            }
        }
        sink.flush()
    }

    /** Masks [message] in place. Returns false when the message must be left out. */
    private fun redactInPlace(message: OtaMessage, masker: NasIdentityMasker, stats: PcapStats): Boolean {
        if (message.channel == LteRrcChannel.PCCH) {
            stats.pagingRemoved++
            return false
        }
        when (message.kind) {
            OtaKind.LTE_NAS -> stats.identitiesMasked += masker.maskNas(message.pdu, message.uplink)
            OtaKind.LTE_RRC -> if (masker.overflowed) {
                stats.rrcRemovedUnmasked++
                return false
            }
        }
        stats.identitiesMasked += masker.maskKnown(message.pdu)
        return true
    }

    private fun qmdlFiles(bundle: ExportBundle): Sequence<ExportedRawFile> =
        bundle.rawFiles().filter { it.path.endsWith(QMDL_SUFFIX, ignoreCase = true) }

    private suspend fun forEachMessage(file: ExportedRawFile, stats: PcapStats, action: (OtaMessage) -> Unit) {
        openFile(file).use { input ->
            val reader = HdlcPacketReader(input, stats)
            var count = 0
            while (true) {
                if (++count % CANCEL_CHECK_PACKETS == 0) currentCoroutineContext().ensureActive()
                val packet = reader.next() ?: break
                when (val decoded = DiagOtaDecoder.decode(packet)) {
                    is Decoded.Message -> action(decoded.message)
                    Decoded.NotOta -> Unit
                    Decoded.ProtectedNas -> stats.protectedNas++
                    Decoded.NrNotConverted -> stats.nrNotConverted++
                    Decoded.UnknownVersion -> stats.unknownVersion++
                    Decoded.UnknownChannel -> stats.unknownChannel++
                    Decoded.Malformed -> stats.malformedPackets++
                }
            }
        }
    }

    private fun openFile(file: ExportedRawFile): InputStream = try {
        file.open()
    } catch (e: IOException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        throw IOException("A raw file of the bundle cannot be opened.", e)
    }

    companion object {
        const val FORMAT_ID: String = "pcap-gsmtap/1"
        const val MIME_TYPE: String = "application/vnd.tcpdump.pcap"
        const val FILE_EXTENSION: String = "pcap"
        private const val QMDL_SUFFIX = ".qmdl"
        private const val CANCEL_CHECK_PACKETS = 256
    }
}
