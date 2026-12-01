package dev.nightjar.mast.quality.static.replay

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The report artefact of a replay gate run: `replay-report.json` (for CI and tools) and
 * `replay-report.txt` (for people). The JSON holds the per-fixture results, the per-analyzer
 * precision and recall with their counts and the baseline deltas, the benign rates per SIM, the
 * failures, and a `baseline_candidate` in the shape of `replay-baseline.json`.
 *
 * Fixture ids, analyzer ids and incident types are the only names in it. It holds no event data.
 */
object ReplayReport {
    const val JSON_FILE: String = "replay-report.json"
    const val TEXT_FILE: String = "replay-report.txt"

    fun json(result: GateResult, baseline: ReplayBaseline): String {
        val w = JsonWriter()
        w.obj {
            field("format") { value(1) }
            field("mode") { value(result.mode.name.lowercase()) }
            field("status") { value(result.status) }
            // Null when the gate did not run: not passed and not failed.
            field("passed") { value(if (result.notAvailable != null) null else result.passed) }
            field("elapsed_ms") { value(result.elapsedMs) }
            field("fixtures") {
                arr(result.fixtures) { r ->
                    obj {
                        field("id") { value(r.fixture.id) }
                        field("source") { value(r.fixture.source.key) }
                        field("benign") { value(r.fixture.benign) }
                        field("expected") { strings(r.fixture.expected.map { it.name }) }
                        field("incidents") { value(r.run?.incidents?.size?.toLong()) }
                        field("findings") { value(r.run?.findings?.size?.toLong()) }
                        field("missing") { strings(r.missing.map { it.name }) }
                        field("unexpected_likely") { strings(r.unexpectedLikely.map { "${it.incidentType.name}@sim${it.sim}" }) }
                        field("deterministic") { value(r.deterministic) }
                        field("determinism_hash") { value(r.run?.determinismHash) }
                        field("problem") { value(r.problem) }
                    }
                }
            }
            field("analyzers") {
                arr(result.analyzers) { m ->
                    val base = baseline.entries[m.analyzerId]
                    obj {
                        field("id") { value(m.analyzerId) }
                        field("version") { value(m.version?.toLong()) }
                        field("types") { strings(m.types.map { it.name }) }
                        field("true_positives") { value(m.truePositives.toLong()) }
                        field("false_positives") { value(m.falsePositives.toLong()) }
                        field("false_negatives") { value(m.falseNegatives.toLong()) }
                        field("precision") { value(m.precision) }
                        field("recall") { value(m.recall) }
                        field("baseline_version") { value(base?.version?.toLong()) }
                        field("precision_delta") { value(delta(m.precision, base?.precision)) }
                        field("recall_delta") { value(delta(m.recall, base?.recall)) }
                    }
                }
            }
            field("benign") {
                arr(result.benign) { s ->
                    obj {
                        field("sim") { value(s.sim.toLong()) }
                        field("days") { value(s.days) }
                        field("worth_a_look") { value(s.worthALook.toLong()) }
                        field("worth_a_look_per_week") { value(s.worthALookPerWeek.takeUnless { it.isNaN() }) }
                        field("likely_attack") { value(s.likelyAttack.toLong()) }
                    }
                }
            }
            field("failures") { strings(result.failures) }
            field("baseline_candidate") {
                obj {
                    field("format") { value(ReplayBaseline.FORMAT.toLong()) }
                    field("analyzers") {
                        obj {
                            for (m in result.analyzers.filter { it.version != null }) {
                                field(m.analyzerId) {
                                    obj {
                                        field("version") { value(m.version?.toLong()) }
                                        field("types") { strings(m.types.map { it.name }) }
                                        field("precision") { value(m.precision) }
                                        field("recall") { value(m.recall) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return w.text()
    }

    fun text(result: GateResult): String = buildString {
        append("Replay gate (${result.mode.name.lowercase()}): ")
        append(if (result.status == "failed") "FAILED" else result.status).append('\n')
        append("Fixtures replayed: ${result.fixtures.count { it.run != null }} of ${result.fixtures.size}\n")
        for (m in result.analyzers) {
            append("Analyzer ${m.analyzerId} v${m.version ?: "?"}: precision ")
            append(m.precision?.let(ReplayGate::fmt) ?: "n/a").append(", recall ")
            append(m.recall?.let(ReplayGate::fmt) ?: "n/a").append('\n')
        }
        for (s in result.benign) {
            append("Benign SIM ${s.sim}: ${ReplayGate.fmt(s.days)} days, ${s.worthALook} Suspicious, ")
            append("${s.likelyAttack} Threat\n")
        }
        if (result.failures.isNotEmpty()) append("Failures:\n")
        result.failures.forEach { append("- ").append(it).append('\n') }
    }

    /** Writes both files into [dir] through temporary files. */
    fun write(result: GateResult, baseline: ReplayBaseline, dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create $dir")
        writeAtomic(File(dir, JSON_FILE), json(result, baseline))
        writeAtomic(File(dir, TEXT_FILE), text(result))
    }

    private fun delta(now: Double?, stored: Double?): Double? = if (now == null || stored == null) null else now - stored

    private fun writeAtomic(target: File, text: String) {
        val temp = File.createTempFile(".${target.name}.", ".tmp", target.parentFile)
        try {
            temp.writeText(text)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}

/** A small JSON writer with two-space indentation. Keys keep the order they are written in. */
internal class JsonWriter {
    private val out = StringBuilder()
    private var indent = 0
    private val first = ArrayDeque<Boolean>()

    fun text(): String = out.toString() + "\n"

    fun obj(body: JsonWriter.() -> Unit) = container('{', '}', body)

    fun <T> arr(items: List<T>, item: JsonWriter.(T) -> Unit) = container('[', ']') {
        for (i in items) element { item(i) }
    }

    fun strings(items: List<String>) = arr(items) { value(it) }

    fun field(name: String, body: JsonWriter.() -> Unit) {
        separator()
        string(name)
        out.append(": ")
        body()
    }

    fun value(v: String?) = if (v == null) out.append("null") else string(v)

    fun value(v: Long?) = out.append(v?.toString() ?: "null")

    fun value(v: Int) = out.append(v)

    fun value(v: Boolean?) = out.append(v?.toString() ?: "null")

    fun value(v: Double?) {
        if (v == null || !v.isFinite()) out.append("null") else out.append(ReplayGate.fmt(v))
    }

    private fun element(body: JsonWriter.() -> Unit) {
        separator()
        body()
    }

    private fun separator() {
        if (first.lastOrNull() == false) out.append(',')
        if (first.isNotEmpty()) first[first.size - 1] = false
        out.append('\n')
        repeat(indent) { out.append("  ") }
    }

    private fun container(open: Char, close: Char, body: JsonWriter.() -> Unit) {
        out.append(open)
        first.addLast(true)
        indent++
        body()
        indent--
        val empty = first.removeLast()
        if (!empty) {
            out.append('\n')
            repeat(indent) { out.append("  ") }
        }
        out.append(close)
    }

    private fun string(s: String) {
        out.append('"')
        for (ch in s) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch < ' ' -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> out.append(ch)
            }
        }
        out.append('"')
    }
}
