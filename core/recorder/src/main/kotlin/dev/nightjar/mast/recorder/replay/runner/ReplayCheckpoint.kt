package dev.nightjar.mast.recorder.replay.runner

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The saved progress of one replay run. It holds everything a resumed run needs, so the run never
 * reads its request again from another column.
 *
 * - [boundaries]: the segment limits, fixed when the run first starts, so a resumed run cuts the
 *   recording at the same times. Null until then. Segment `i` is `boundaries[i]` (inclusive) to
 *   `boundaries[i + 1]` (exclusive).
 * - [nextSegment]: the first segment that is not saved yet.
 * - [summary]: the totals of the saved segments.
 *
 * Segments: each boot of the recording is one segment. A reboot also restarts the live pipeline, so
 * the analyzers and the correlator start empty at each boot in the live app too. A segment is saved
 * with its findings in one store transaction, so a run that stops in a segment repeats only that
 * segment, and a resumed run gives the same results as a run that never stopped.
 */
data class ReplayCheckpoint(
    val range: ReplayRange,
    val analyzers: List<ReplayAnalyzer>,
    val boundaries: List<Long>? = null,
    val nextSegment: Int = 0,
    val summary: ReplaySummary = ReplaySummary(),
) {
    init {
        if (boundaries != null) {
            require(boundaries.size in 2..MAX_SEGMENTS + 1) { "A run has from 1 to $MAX_SEGMENTS segments." }
            require(boundaries.zipWithNext().all { (a, b) -> a <= b }) { "Segment limits go up." }
            require(nextSegment in 0..boundaries.size - 1) { "The next segment is inside the run: $nextSegment" }
        } else {
            require(nextSegment == 0) { "A run without segments has not started a segment." }
        }
    }

    /** The number of segments, or 0 before they are fixed. */
    val segmentCount: Int get() = boundaries?.let { it.size - 1 } ?: 0

    /** The range of segment [index], with the SIM selection of the run. */
    fun segment(index: Int): ReplayRange {
        val limits = requireNotNull(boundaries) { "The segments are not fixed yet." }
        return ReplayRange(limits[index], limits[index + 1], range.sims)
    }

    /** The checkpoint as bytes for the `replay_runs.checkpoint` column. */
    fun encode(): ByteString {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeByte(FORMAT)
            out.writeLong(range.fromMs)
            out.writeLong(range.toMs)
            val sims = range.sims.sorted()
            out.writeInt(sims.size)
            sims.forEach(out::writeInt)
            out.writeInt(analyzers.size)
            analyzers.forEach { out.writeUTF(it.id); out.writeInt(it.version ?: 0) }
            val limits = boundaries.orEmpty()
            out.writeInt(limits.size)
            limits.forEach(out::writeLong)
            out.writeInt(nextSegment)
            writeSummary(out, summary)
        }
        return bytes.toByteArray().toByteString()
    }

    companion object {
        /** The most segments one run has. More boots than this share segments. */
        const val MAX_SEGMENTS: Int = 1024

        private const val MAGIC: Int = 0x4E4A5250 // "NJRP"
        private const val FORMAT: Int = 1
        private const val MAX_BYTES: Int = 4 * 1024 * 1024

        /**
         * Reads a checkpoint. Returns null for bytes that are not a whole checkpoint of this format:
         * a wrong header, a cut or long file, a count above its limit, or values that break a rule.
         */
        fun decode(bytes: ByteString): ReplayCheckpoint? {
            if (bytes.size > MAX_BYTES) return null
            return try {
                DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { input ->
                    if (input.readInt() != MAGIC || input.readUnsignedByte() != FORMAT) return null
                    val fromMs = input.readLong()
                    val toMs = input.readLong()
                    val sims = (0 until count(input, ReplayRequest.MAX_SIMS)).map { input.readInt() }.toSet()
                    val analyzers = (0 until count(input, ReplayRequest.MAX_ANALYZERS)).map {
                        val id = input.readUTF()
                        val version = input.readInt()
                        ReplayAnalyzer(id, if (version == 0) null else version)
                    }
                    val limitCount = count(input, MAX_SEGMENTS + 1)
                    val limits = (0 until limitCount).map { input.readLong() }
                    val next = input.readInt()
                    val summary = readSummary(input)
                    if (input.read() != -1) return null
                    ReplayCheckpoint(
                        range = ReplayRange(fromMs, toMs, sims),
                        analyzers = analyzers,
                        boundaries = limits.ifEmpty { null },
                        nextSegment = next,
                        summary = summary,
                    )
                }
            } catch (e: IOException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        /**
         * The segment limits of [range]: one segment per boot, in the order the recorded event
         * source reads the boots (first event time, then boot ID). A boot that starts at or before
         * the previous limit joins the previous segment. A range without boots is one segment. More
         * than [MAX_SEGMENTS] boots share segments, so the count stays bounded.
         */
        fun plan(range: ReplayRange, boots: List<RecordedBoot>): List<Long> {
            val limits = ArrayList<Long>()
            limits += range.fromMs
            boots.sortedWith(compareBy<RecordedBoot> { it.firstMs }.thenBy { it.bootId })
                .distinctBy { it.bootId }
                .drop(1)
                .forEach { boot ->
                    val start = boot.firstMs
                    if (start > limits.last() && start < range.toMs) limits += start
                }
            limits += range.toMs
            if (limits.size - 1 <= MAX_SEGMENTS) return limits
            // Keep the first and last limit and an even spread of the inner ones.
            val inner = limits.subList(1, limits.size - 1)
            val keep = MAX_SEGMENTS - 1
            val thinned = ArrayList<Long>(MAX_SEGMENTS + 1)
            thinned += limits.first()
            for (i in 0 until keep) {
                val at = ((i.toLong() + 1L) * inner.size / (keep + 1L)).toInt().coerceIn(0, inner.size - 1)
                val value = inner[at]
                if (value > thinned.last()) thinned += value
            }
            thinned += limits.last()
            return thinned
        }

        private fun count(input: DataInputStream, max: Int): Int {
            val n = input.readInt()
            if (n < 0 || n > max) throw IOException("A count is out of range: $n")
            return n
        }

        private fun writeSummary(out: DataOutputStream, s: ReplaySummary) {
            out.writeInt(s.segmentsDone)
            out.writeLong(s.eventsRead)
            out.writeLong(s.eventsReplayed)
            out.writeLong(s.eventsUndecodable)
            out.writeLong(s.findings)
            out.writeLong(s.findingsDropped)
            out.writeLong(s.incidents)
            out.writeInt(s.analyzers.size)
            s.analyzers.forEach { (key, total) ->
                out.writeUTF(key.first)
                out.writeInt(key.second)
                out.writeUTF(total.origin)
                out.writeLong(total.findings)
            }
            out.writeLong(s.analyzersDropped)
            out.writeInt(s.signals.size)
            s.signals.forEach { (key, value) ->
                out.writeUTF(key.signalKey)
                out.writeInt(key.sim)
                out.writeInt(key.verdict.code)
                out.writeLong(value)
            }
            out.writeLong(s.signalsDropped)
            out.writeInt(s.problems.size)
            s.problems.forEach(out::writeUTF)
            out.writeLong(s.problemsDropped)
        }

        private fun readSummary(input: DataInputStream): ReplaySummary {
            val segmentsDone = input.readInt()
            val counts = LongArray(6) { input.readLong() }
            val analyzers = LinkedHashMap<Pair<String, Int>, AnalyzerTotal>()
            repeat(count(input, ReplaySummary.MAX_ANALYZERS)) {
                val id = input.readUTF()
                val version = input.readInt()
                analyzers[id to version] = AnalyzerTotal(input.readUTF(), input.readLong())
            }
            val analyzersDropped = input.readLong()
            val signals = LinkedHashMap<SignalVerdictKey, Long>()
            repeat(count(input, ReplaySummary.MAX_SIGNALS)) {
                val signal = input.readUTF()
                val sim = input.readInt()
                val verdict = Verdict.fromCode(input.readInt()) ?: throw IOException("Unknown verdict code.")
                signals[SignalVerdictKey(signal, sim, verdict)] = input.readLong()
            }
            val signalsDropped = input.readLong()
            val problems = (0 until count(input, ReplaySummary.MAX_PROBLEMS)).map { input.readUTF() }
            val problemsDropped = input.readLong()
            val all = counts.toList() + analyzersDropped + signalsDropped + problemsDropped +
                analyzers.values.map { it.findings } + signals.values
            if (segmentsDone < 0 || all.any { it < 0 }) throw IOException("A count is negative.")
            return ReplaySummary(
                segmentsDone = segmentsDone,
                eventsRead = counts[0],
                eventsReplayed = counts[1],
                eventsUndecodable = counts[2],
                findings = counts[3],
                findingsDropped = counts[4],
                incidents = counts[5],
                analyzers = analyzers,
                analyzersDropped = analyzersDropped,
                signals = signals,
                signalsDropped = signalsDropped,
                problems = problems,
                problemsDropped = problemsDropped,
            )
        }
    }
}
