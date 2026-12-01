package dev.nightjar.mast.quality.static.replay

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** FAST: the pull-request subset. FULL: the nightly run of every entry. */
enum class ReplayMode { FAST, FULL }

/** The result of one fixture. [run] is null when the fixture could not be replayed. */
class FixtureResult(
    val fixture: ReplayFixture,
    val run: ReplayRun?,
    val missing: Set<IncidentType>,
    val unexpectedLikely: List<ReplayIncident>,
    val deterministic: Boolean?,
    val problem: String?,
)

/** Precision and recall of one analyzer over the replayed corpus, with the counts behind them. */
class AnalyzerMetrics(
    val analyzerId: String,
    val version: Int?,
    val types: Set<IncidentType>,
    val truePositives: Int,
    val falsePositives: Int,
    val falseNegatives: Int,
) {
    /** In percentage points, or null when the analyzer raised nothing. */
    val precision: Double? get() = ratio(truePositives, truePositives + falsePositives)

    /** In percentage points, or null when no fixture is labelled with one of [types]. */
    val recall: Double? get() = ratio(truePositives, truePositives + falseNegatives)

    private fun ratio(part: Int, whole: Int): Double? = if (whole == 0) null else part * PERCENT / whole

    private companion object {
        const val PERCENT = 100.0
    }
}

/** The benign false-alarm result of one SIM slot. */
class SimBenign(
    val sim: Int,
    val days: Double,
    val worthALook: Int,
    val likelyAttack: Int,
) {
    val worthALookPerWeek: Double get() = if (days > 0) worthALook * DAYS_PER_WEEK / days else Double.NaN

    companion object {
        const val DAYS_PER_WEEK: Double = 7.0
    }
}

/**
 * The whole result. The gate passes only when it ran ([notAvailable] is null) and [failures] is
 * empty. A gate that could not run is neither passed nor failed: [notAvailable] says why.
 */
class GateResult(
    val mode: ReplayMode,
    val fixtures: List<FixtureResult>,
    val analyzers: List<AnalyzerMetrics>,
    val benign: List<SimBenign>,
    val failures: List<String>,
    val elapsedMs: Long,
    val notAvailable: String? = null,
) {
    val passed: Boolean get() = notAvailable == null && failures.isEmpty()

    /** "passed", "failed" or "not available: <reason>". */
    val status: String get() = when {
        notAvailable != null -> "$NOT_AVAILABLE: $notAvailable"
        failures.isEmpty() -> "passed"
        else -> "failed"
    }

    companion object {
        const val NOT_AVAILABLE: String = "not available"

        /** The reason when no [ReplayDriver] is registered. */
        const val NO_ENGINE: String = "no replay engine"

        /** A result for a gate that did not run, for example because no engine is registered. */
        fun notAvailable(mode: ReplayMode, reason: String): GateResult =
            GateResult(mode, emptyList(), emptyList(), emptyList(), emptyList(), 0L, notAvailable = reason)
    }
}

/**
 * The replay gate. It replays the corpus through a [ReplayDriver] and applies the checks:
 * - every mode: each replayed fixture yields every expected incident and no Threat it does
 *   not expect, and two replays of it give byte-identical output and the same engine hash;
 * - fast mode: the pull-request subset (`fast: true` entries) finishes within [fastBudgetMs];
 * - full mode: per-analyzer precision and recall do not drop more than [MAX_DROP_POINTS] against
 *   the baseline, and the benign corpus gives at most one Suspicious per week per SIM and no
 *   Threat, over at least [MIN_BENIGN_DAYS] days per SIM.
 *
 * A fixture whose file is missing or whose sha256 differs is a failure, never a skip.
 */
class ReplayGate(
    private val driver: ReplayDriver,
    private val baseline: ReplayBaseline,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val fastBudgetMs: Long = FAST_BUDGET_MS,
) {

    fun run(all: List<ReplayFixture>, mode: ReplayMode): GateResult {
        val start = clockMs()
        val failures = ArrayList<String>()
        val selected = if (mode == ReplayMode.FAST) all.filter { it.fast } else all
        val results = selected.map { replay(it) }
        for (r in results) {
            val id = r.fixture.id
            r.problem?.let { failures += "$id: $it" }
            if (r.missing.isNotEmpty()) failures += "$id: expected incident missing: ${r.missing.joinToString { it.name }}"
            for (incident in r.unexpectedLikely) {
                failures += "$id: unexpected Threat ${incident.incidentType.name} on SIM ${incident.sim}"
            }
            if (r.deterministic == false) failures += "$id: two replays gave different output"
        }
        var analyzers = emptyList<AnalyzerMetrics>()
        var benign = emptyList<SimBenign>()
        if (mode == ReplayMode.FULL) {
            val replayed = results.filter { it.run != null }
            analyzers = metrics(replayed)
            failures += regressions(analyzers)
            if (all.any { it.benign }) {
                benign = benign(replayed.filter { it.fixture.benign })
                failures += benignFailures(benign)
            } else {
                failures += "no benign corpus: the false-alarm check needs at least $MIN_BENIGN_DAYS days per SIM"
            }
        }
        val elapsed = clockMs() - start
        if (mode == ReplayMode.FAST && elapsed > fastBudgetMs) {
            failures += "the fast subset took ${elapsed / MS_PER_S} s, more than ${fastBudgetMs / MS_PER_S} s"
        }
        return GateResult(mode, results, analyzers, benign, failures, elapsed)
    }

    private fun replay(fixture: ReplayFixture): FixtureResult {
        fun failed(problem: String) = FixtureResult(fixture, null, emptySet(), emptyList(), null, problem)
        val digest = try {
            sha256(fixture.file)
        } catch (e: IOException) {
            val hint = if (fixture.source.committed) "" else " (the replay job downloads it before the gate)"
            return failed("fixture file ${fixture.file.name} cannot be read$hint")
        }
        if (digest != fixture.sha256) return failed("sha256 of the fixture file does not match the manifest")
        val first: ReplayRun
        val second: ReplayRun
        try {
            first = driver.run(fixture)
            second = driver.run(fixture)
        } catch (e: Exception) {
            return failed("replay failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        val deterministic = first.canonicalBytes().contentEquals(second.canonicalBytes()) &&
            first.determinismHash == second.determinismHash
        val seen = first.incidents.mapTo(HashSet()) { it.incidentType }
        val missing = fixture.expected.filterTo(LinkedHashSet()) { it !in seen }
        val unexpected = first.incidents.filter { it.verdict == Verdict.LIKELY_ATTACK && it.incidentType !in fixture.expected }
        return FixtureResult(fixture, first, missing, unexpected, deterministic, null)
    }

    /**
     * Counts per analyzer, on (fixture, incident type) pairs so a repeated finding counts once:
     * a raised pair is a true positive when the fixture expects that type, else a false positive;
     * an expected pair of one of the analyzer's types that it did not raise is a false negative.
     */
    private fun metrics(results: List<FixtureResult>): List<AnalyzerMetrics> {
        val ids = sortedSetOf<String>()
        ids += driver.analyzerVersions.keys
        ids += baseline.entries.keys
        results.forEach { r -> r.run?.findings?.forEach { ids += it.analyzerId } }
        return ids.map { id ->
            val raised = results.associate { r ->
                r.fixture.id to r.run?.findings.orEmpty().filter { it.analyzerId == id }.mapTo(HashSet()) { it.incidentType }
            }
            val types = LinkedHashSet<IncidentType>()
            baseline.entries[id]?.types?.let { types += it }
            raised.values.forEach { types += it }
            var tp = 0
            var fp = 0
            var fn = 0
            for (r in results) {
                val got = raised[r.fixture.id].orEmpty()
                for (t in got) if (t in r.fixture.expected) tp++ else fp++
                for (t in r.fixture.expected) if (t in types && t !in got) fn++
            }
            val version = results.flatMap { it.run?.findings.orEmpty() }.filter { it.analyzerId == id }
                .maxOfOrNull { it.analyzerVersion } ?: driver.analyzerVersions[id]
            AnalyzerMetrics(id, version, types, tp, fp, fn)
        }
    }

    private fun regressions(metrics: List<AnalyzerMetrics>): List<String> {
        val byId = metrics.associateBy { it.analyzerId }
        val out = ArrayList<String>()
        for ((id, base) in baseline.entries) {
            val m = byId[id]
            if (m == null || (m.version == null && !driver.analyzerVersions.containsKey(id))) {
                out += "analyzer $id is in the baseline but did not run"
                continue
            }
            out += drop(id, m.version, "precision", base.precision, m.precision)
            out += drop(id, m.version, "recall", base.recall, m.recall)
        }
        return out
    }

    private fun drop(id: String, version: Int?, what: String, stored: Double?, now: Double?): List<String> {
        if (stored == null) return emptyList()
        if (now == null) return listOf("analyzer $id version $version: no $what data, baseline ${fmt(stored)}")
        return if (stored - now > MAX_DROP_POINTS + EPSILON) {
            listOf("analyzer $id version $version: $what ${fmt(now)} dropped more than $MAX_DROP_POINTS points from ${fmt(stored)}")
        } else {
            emptyList()
        }
    }

    private fun benign(results: List<FixtureResult>): List<SimBenign> {
        val sims = results.flatMapTo(sortedSetOf<Int>()) { it.run?.simsCovered.orEmpty() }
        return sims.map { sim ->
            val covering = results.filter { sim in it.run?.simsCovered.orEmpty() }
            val incidents = covering.flatMap { r -> r.run?.incidents.orEmpty().filter { it.sim == sim } }
            val worth = incidents.count { it.verdict == Verdict.WORTH_A_LOOK }
            val likely = incidents.count { it.verdict == Verdict.LIKELY_ATTACK }
            val days = covering.sumOf { it.fixture.days ?: 0.0 }
            SimBenign(sim, days, worth, likely)
        }
    }

    private fun benignFailures(sims: List<SimBenign>): List<String> {
        if (sims.isEmpty()) return listOf("the benign corpus replayed no SIM")
        val out = ArrayList<String>()
        for (s in sims) {
            if (s.days < MIN_BENIGN_DAYS) out += "benign corpus for SIM ${s.sim} has ${fmt(s.days)} days, needs $MIN_BENIGN_DAYS"
            if (s.likelyAttack > 0) out += "benign corpus: ${s.likelyAttack} Threat on SIM ${s.sim}"
            if (s.days > 0 && s.worthALookPerWeek > MAX_WORTH_A_LOOK_PER_WEEK) {
                out += "benign corpus: ${fmt(s.worthALookPerWeek)} Suspicious per week on SIM ${s.sim}, at most 1"
            }
        }
        return out
    }

    companion object {
        /** The pull-request subset must finish in 10 minutes. */
        const val FAST_BUDGET_MS: Long = 10L * 60 * 1000

        /** The largest allowed drop of precision or recall, in percentage points. */
        const val MAX_DROP_POINTS: Double = 5.0

        /** The benign corpus must cover each SIM for at least this many days. */
        const val MIN_BENIGN_DAYS: Double = 7.0

        const val MAX_WORTH_A_LOOK_PER_WEEK: Double = 1.0
        private const val EPSILON = 1e-9
        private const val MS_PER_S = 1000L

        fun fmt(value: Double): String = if (value.isNaN()) "n/a" else String.format(java.util.Locale.ROOT, "%.2f", value)

        /** Lower-case hex sha256 of [file]. Throws when it cannot be read. */
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private const val BUFFER_BYTES = 64 * 1024
    }
}
