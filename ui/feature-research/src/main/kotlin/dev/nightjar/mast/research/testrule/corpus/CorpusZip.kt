package dev.nightjar.mast.research.testrule.corpus

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** The kind of capture in a corpus trace. */
enum class CaptureFormat(val extension: String) {
    QMDL("qmdl"),
    PCAP("pcap"),
}

/**
 * A trace read from an import zip, before it is stored.
 *
 * @property captureName The file name of the capture inside the zip, without folders.
 * @property sha256 The SHA-256 of the capture, in lower-case hexadecimal.
 */
class ImportedTrace(
    val captureName: String,
    val format: CaptureFormat,
    val capture: ByteArray,
    val sha256: String,
    val origin: TraceOrigin,
    val labels: List<CorpusLabel>,
    val labelsJson: String,
)

/** Why an import zip was refused. */
enum class ZipProblemKind {
    NOT_A_ZIP,
    READ_FAILED,
    TOO_LARGE,
    TOO_MANY_ENTRIES,
    UNSAFE_NAME,
    NO_CAPTURE,
    MORE_THAN_ONE_CAPTURE,
    NO_LABELS,
    MORE_THAN_ONE_LABELS,
    EMPTY_CAPTURE,
    LABELS_NOT_TEXT,
    UNEXPECTED_FILE,
}

/** The result of [readCorpusZip]. */
sealed interface ZipResult {
    data class Ok(val trace: ImportedTrace) : ZipResult

    /** The zip itself is not acceptable. [detail] is an entry name or reason, never file content. */
    data class Refused(val kind: ZipProblemKind, val detail: String? = null) : ZipResult

    /** The zip is acceptable, but `labels.json` is not valid. */
    data class BadLabels(val problems: List<LabelProblem>) : ZipResult
}

/** Limits for one import zip. */
data class ZipLimits(
    val maxCaptureBytes: Long = 256L * 1024 * 1024,
    val maxLabelsBytes: Long = 4L * 1024 * 1024,
    val maxEntries: Int = 64,
)

private const val LABELS_NAME = "labels.json"
private const val BUFFER = 64 * 1024

/** Names that zip tools add and that carry no data. */
private fun isJunk(name: String): Boolean {
    val base = name.substringAfterLast('/')
    return name.startsWith("__MACOSX/") || base == ".DS_Store" || base == "Thumbs.db" || base.startsWith("._")
}

private fun isUnsafe(name: String): Boolean =
    name.isEmpty() || name.startsWith("/") || name.contains('\\') || name.contains('\u0000') ||
        name.split('/').any { it == ".." } || (name.length > 1 && name[1] == ':')

/**
 * Reads an import zip from [input]: exactly one capture (`.qmdl` or `.pcap`, in any folder) and
 * exactly one `labels.json`. Junk entries from zip tools are skipped; any other file is refused,
 * so that the user knows what the trace holds. Sizes are checked while reading, not from the zip
 * header, because the header can lie. It never throws; the caller closes [input].
 */
fun readCorpusZip(input: InputStream, limits: ZipLimits = ZipLimits()): ZipResult {
    var capture: Pair<String, ByteArray>? = null
    var labels: ByteArray? = null
    var entries = 0
    try {
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: break
            entries++
            if (entries > limits.maxEntries) return ZipResult.Refused(ZipProblemKind.TOO_MANY_ENTRIES)
            val name = entry.name
            if (isUnsafe(name)) return ZipResult.Refused(ZipProblemKind.UNSAFE_NAME, name.take(DETAIL))
            if (entry.isDirectory || isJunk(name)) continue
            val base = name.substringAfterLast('/')
            val format = CaptureFormat.entries.firstOrNull { base.lowercase().endsWith("." + it.extension) }
            when {
                base.equals(LABELS_NAME, ignoreCase = true) -> {
                    if (labels != null) return ZipResult.Refused(ZipProblemKind.MORE_THAN_ONE_LABELS)
                    labels = zip.readCapped(limits.maxLabelsBytes)
                        ?: return ZipResult.Refused(ZipProblemKind.TOO_LARGE, base.take(DETAIL))
                }
                format != null -> {
                    if (capture != null) return ZipResult.Refused(ZipProblemKind.MORE_THAN_ONE_CAPTURE)
                    val bytes = zip.readCapped(limits.maxCaptureBytes)
                        ?: return ZipResult.Refused(ZipProblemKind.TOO_LARGE, base.take(DETAIL))
                    capture = base to bytes
                }
                else -> return ZipResult.Refused(ZipProblemKind.UNEXPECTED_FILE, base.take(DETAIL))
            }
        }
    } catch (error: ZipException) {
        return ZipResult.Refused(ZipProblemKind.NOT_A_ZIP)
    } catch (error: IOException) {
        return ZipResult.Refused(ZipProblemKind.READ_FAILED)
    } catch (error: IllegalArgumentException) {
        // ZipInputStream throws this for an entry name that is not valid UTF-8.
        return ZipResult.Refused(ZipProblemKind.NOT_A_ZIP)
    }
    if (entries == 0) return ZipResult.Refused(ZipProblemKind.NOT_A_ZIP)
    val (captureName, bytes) = capture ?: return ZipResult.Refused(ZipProblemKind.NO_CAPTURE)
    val labelBytes = labels ?: return ZipResult.Refused(ZipProblemKind.NO_LABELS)
    if (bytes.isEmpty()) return ZipResult.Refused(ZipProblemKind.EMPTY_CAPTURE)
    val text = decodeUtf8(labelBytes) ?: return ZipResult.Refused(ZipProblemKind.LABELS_NOT_TEXT)
    return when (val parsed = parseLabels(text.removePrefix("\uFEFF"))) {
        is LabelsResult.Invalid -> ZipResult.BadLabels(parsed.problems)
        is LabelsResult.Ok -> {
            val format = CaptureFormat.entries.first { captureName.lowercase().endsWith("." + it.extension) }
            ZipResult.Ok(
                ImportedTrace(captureName, format, bytes, sha256Hex(bytes), parsed.origin, parsed.labels, text),
            )
        }
    }
}

/** Reads the current entry; null when it is longer than [max] bytes. */
private fun InputStream.readCapped(max: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        total += n
        if (total > max) return null
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

private fun decodeUtf8(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}.getOrNull()

/** The SHA-256 of [bytes] in lower-case hexadecimal. */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private const val DETAIL = 80
