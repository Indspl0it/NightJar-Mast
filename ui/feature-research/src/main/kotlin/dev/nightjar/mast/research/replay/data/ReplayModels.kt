package dev.nightjar.mast.research.replay.data

import kotlinx.coroutines.flow.Flow

/** A capture file format that the bridge can decode offline. */
enum class CaptureFormat(val extensions: Set<String>) {
    QMDL(setOf("qmdl", "qmdl2")),
    PCAP(setOf("pcap", "cap")),
    PCAPNG(setOf("pcapng")),
    ;

    companion object {
        /**
         * The format from the first bytes, else from the file name. PCAP and PCAPNG have a magic
         * number; QMDL has none, so it needs its extension. Null when neither fits.
         */
        fun detect(name: String, head: ByteArray): CaptureFormat? {
            magic(head)?.let { return it }
            val extension = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { extension in it.extensions && it == QMDL }
        }

        private fun magic(head: ByteArray): CaptureFormat? {
            if (head.size < 4) return null
            val b = head.take(4).map { it.toInt() and 0xFF }
            return when (b) {
                listOf(0xD4, 0xC3, 0xB2, 0xA1), listOf(0xA1, 0xB2, 0xC3, 0xD4),
                listOf(0x4D, 0x3C, 0xB2, 0xA1), listOf(0xA1, 0xB2, 0x3C, 0x4D),
                -> PCAP
                listOf(0x0A, 0x0D, 0x0D, 0x0A) -> PCAPNG
                else -> null
            }
        }
    }
}

/**
 * A capture file in app storage. The file is encrypted at rest; [sha256] is the hash of the
 * original bytes, so the user can match it with the source file.
 */
data class ImportedCapture(
    val id: String,
    val displayName: String,
    val format: CaptureFormat,
    val bytes: Long,
    val sha256: String,
    val importedAtMs: Long,
)

/** What a replay reads. */
sealed interface ReplaySource {
    /**
     * A time range of the recorder. [sims] holds SIM slot indexes; empty means all SIMs.
     */
    data class RecorderRange(val fromMs: Long, val toMs: Long, val sims: Set<Int> = emptySet()) : ReplaySource {
        init {
            require(fromMs in 0..toMs) { "A range starts at or before its end, at 0 or later." }
        }
    }

    /** An imported capture file. */
    data class File(val capture: ImportedCapture) : ReplaySource
}

/** Where an analyzer version comes from. */
enum class VersionOrigin { BUNDLED, PREVIOUS, PLUGIN }

/** One installed version of one analyzer. */
data class AnalyzerVersion(
    val analyzerId: String,
    val title: String,
    val version: String,
    val origin: VersionOrigin,
) {
    /** A key that is unique among installed versions. */
    val key: String get() = "$analyzerId@$version#${origin.name.lowercase()}"
}

/** A replay run: one source, one to four analyzer versions. */
data class ReplayRequest(val source: ReplaySource, val versions: List<AnalyzerVersion>) {
    init {
        require(versions.size in 1..MAX_VERSIONS) { "A run has 1 to $MAX_VERSIONS analyzer versions." }
        require(versions.map { it.key }.toSet().size == versions.size) { "Each version appears once." }
    }

    companion object {
        const val MAX_VERSIONS: Int = 4
    }
}

/** The verdict of a replay finding. */
enum class ReplayVerdict { LIKELY, WORTH_A_LOOK, INFO }

/**
 * One finding of a replay.
 *
 * @property key Matches the same finding across versions: the signal and its start.
 * @property evidence The event references that support it, for the evidence view.
 */
data class ReplayFinding(
    val key: String,
    val atMs: Long,
    val title: String,
    val verdict: ReplayVerdict,
    val evidence: List<String> = emptyList(),
)

/**
 * The findings of one analyzer version.
 *
 * @property inputEvents how many replayed events had a type that the analyzer reads; for an analyzer
 *   that names no event type, every replayed event. Null when the runner cannot tell. 0 means the
 *   analyzer had no input in the range, so its 0 findings say nothing about the analyzer.
 */
data class VersionResult(
    val version: AnalyzerVersion,
    val findings: List<ReplayFinding>,
    val inputEvents: Long? = null,
) {
    fun verdictCounts(): Map<ReplayVerdict, Int> =
        ReplayVerdict.entries.associateWith { verdict -> findings.count { it.verdict == verdict } }
}

/**
 * What a whole run read.
 *
 * @property eventsRead the events read from the source.
 * @property eventsReplayed the events that went through the analyzers.
 * @property eventsUndecodable the source records that held no readable event.
 * @property segments the recorded boots that the range was cut into.
 * @property fromMs the range start, or null for a file.
 * @property toMs the range end, or null for a file.
 * @property runId the row of the saved run, or null when the run is not saved.
 * @property saveFailed true when the run could not be saved, so the history does not hold it.
 */
data class ReplayTotals(
    val eventsRead: Long = 0,
    val eventsReplayed: Long = 0,
    val eventsUndecodable: Long = 0,
    val segments: Int = 0,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val runId: Long? = null,
    val saveFailed: Boolean = false,
)

/** One step of a running replay. */
sealed interface ReplayProgress {
    /** [fraction] is 0 to 1. */
    data class Running(val fraction: Float) : ReplayProgress

    data class Done(val results: List<VersionResult>, val totals: ReplayTotals = ReplayTotals()) : ReplayProgress

    /**
     * The run stopped. A decode failure never gives findings. [reason] is a short technical text
     * from the decoder or runner.
     */
    data class Failed(val reason: String, val decodeError: Boolean) : ReplayProgress
}

/** The installed analyzer versions. The analyzer registry binds it. */
interface AnalyzerCatalog {
    suspend fun versions(): List<AnalyzerVersion>
}

/** The replay runner. The recorder module binds it. */
interface ReplayRunner {
    /** True when the bridge can decode files offline. Without it, the file option is off. */
    val canDecodeFiles: Flow<Boolean>

    /** Runs [request]. The flow ends after [ReplayProgress.Done] or [ReplayProgress.Failed]. */
    fun run(request: ReplayRequest): Flow<ReplayProgress>
}
