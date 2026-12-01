package dev.nightjar.mast.research.testrule.corpus

/** Where a labelled trace comes from. */
enum class TraceOrigin(val key: String) {
    SRSRAN("srsran"),
    OPEN5GS("open5gs"),
    DEVILRAY("devilray"),
    SNOOPSNITCH("snoopsnitch"),
    RAYHUNTER("rayhunter"),
    OTHER("other"),
    ;

    companion object {
        /** The origin with [key], or null when the key is not known. */
        fun of(key: String): TraceOrigin? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One labelled interval of a trace, in trace milliseconds.
 *
 * @property attack True for an attack interval, false for a benign interval.
 * @property signalIds The signals that the interval shows. A benign interval can have none.
 */
data class CorpusLabel(val fromMs: Long, val toMs: Long, val attack: Boolean, val signalIds: List<String>)

/** Why a label file is not valid. */
enum class LabelProblemKind {
    NOT_JSON,
    WRONG_SHAPE,
    UNKNOWN_ORIGIN,
    NO_LABELS,
    TOO_MANY_LABELS,
    MISSING_FIELD,
    WRONG_TYPE,
    NEGATIVE_TIME,
    END_BEFORE_START,
    BAD_SIGNAL_ID,
    ATTACK_WITHOUT_SIGNAL,
    UNKNOWN_FIELD,
}

/**
 * One problem in a label file.
 *
 * @property index The label entry (from 0), or null for a problem with the whole file.
 * @property detail The field name or parser reason, for the screen. It holds no user data.
 */
data class LabelProblem(val kind: LabelProblemKind, val index: Int? = null, val detail: String? = null)

/** The result of reading a label file. */
sealed interface LabelsResult {
    data class Ok(val origin: TraceOrigin, val labels: List<CorpusLabel>) : LabelsResult

    data class Invalid(val problems: List<LabelProblem>) : LabelsResult
}

/** The most labels one file can hold. */
const val MAX_LABELS: Int = 10_000

private val SIGNAL_ID = Regex("^[a-z][a-z0-9_.]{0,63}$")
private val LABEL_FIELDS = setOf("from_ms", "to_ms", "attack", "signal_ids", "origin")
private val FILE_FIELDS = setOf("origin", "labels")

/**
 * Reads `labels.json`. The file is either an array of labels (origin "other" unless every label
 * names the same origin) or an object with `origin` and `labels`. Each label has `from_ms`,
 * `to_ms` (not negative, end not before start), `attack` and `signal_ids` (lower-case IDs). An
 * attack label needs at least one signal. Unknown fields are problems, so that a typo never drops
 * a label silently. Every problem is listed, not only the first.
 */
fun parseLabels(text: String): LabelsResult {
    val root = when (val parsed = MiniJson.parse(text)) {
        is JsonResult.Invalid ->
            return LabelsResult.Invalid(listOf(LabelProblem(LabelProblemKind.NOT_JSON, detail = parsed.reason)))
        is JsonResult.Ok -> parsed.value
    }
    val problems = mutableListOf<LabelProblem>()
    val (fileOrigin, entries) = when (root) {
        is List<*> -> null to root
        is Map<*, *> -> {
            root.keys.filterNot { it in FILE_FIELDS }.forEach {
                problems += LabelProblem(LabelProblemKind.UNKNOWN_FIELD, detail = it.toString())
            }
            val origin = when (val value = root["origin"]) {
                null -> null
                is String -> TraceOrigin.of(value) ?: run {
                    problems += LabelProblem(LabelProblemKind.UNKNOWN_ORIGIN, detail = value.take(DETAIL_CHARS))
                    null
                }
                else -> {
                    problems += LabelProblem(LabelProblemKind.WRONG_TYPE, detail = "origin")
                    null
                }
            }
            val labels = root["labels"] as? List<*>
                ?: return LabelsResult.Invalid(problems + LabelProblem(LabelProblemKind.WRONG_SHAPE, detail = "labels"))
            origin to labels
        }
        else -> return LabelsResult.Invalid(listOf(LabelProblem(LabelProblemKind.WRONG_SHAPE)))
    }
    if (entries.isEmpty()) problems += LabelProblem(LabelProblemKind.NO_LABELS)
    if (entries.size > MAX_LABELS) {
        return LabelsResult.Invalid(problems + LabelProblem(LabelProblemKind.TOO_MANY_LABELS))
    }
    val labels = mutableListOf<CorpusLabel>()
    val labelOrigins = mutableSetOf<TraceOrigin>()
    entries.forEachIndexed { index, entry ->
        val label = readLabel(entry, index, problems, labelOrigins)
        if (label != null) labels += label
    }
    if (problems.isNotEmpty()) return LabelsResult.Invalid(problems)
    val origin = fileOrigin ?: labelOrigins.singleOrNull() ?: TraceOrigin.OTHER
    return LabelsResult.Ok(origin, labels.sortedBy { it.fromMs })
}

private fun readLabel(
    entry: Any?,
    index: Int,
    problems: MutableList<LabelProblem>,
    origins: MutableSet<TraceOrigin>,
): CorpusLabel? {
    val map = entry as? Map<*, *> ?: run {
        problems += LabelProblem(LabelProblemKind.WRONG_TYPE, index)
        return null
    }
    val before = problems.size
    map.keys.filterNot { it in LABEL_FIELDS }.forEach {
        problems += LabelProblem(LabelProblemKind.UNKNOWN_FIELD, index, it.toString().take(DETAIL_CHARS))
    }
    val from = long(map, "from_ms", index, problems)
    val to = long(map, "to_ms", index, problems)
    val attack = when (val value = map["attack"]) {
        null -> {
            problems += LabelProblem(LabelProblemKind.MISSING_FIELD, index, "attack")
            null
        }
        is Boolean -> value
        else -> {
            problems += LabelProblem(LabelProblemKind.WRONG_TYPE, index, "attack")
            null
        }
    }
    val signals = when (val value = map["signal_ids"]) {
        null -> {
            problems += LabelProblem(LabelProblemKind.MISSING_FIELD, index, "signal_ids")
            null
        }
        is List<*> -> value.mapNotNull { id ->
            if (id is String && SIGNAL_ID.matches(id)) {
                id
            } else {
                problems += LabelProblem(LabelProblemKind.BAD_SIGNAL_ID, index, (id as? String)?.take(DETAIL_CHARS))
                null
            }
        }.distinct()
        else -> {
            problems += LabelProblem(LabelProblemKind.WRONG_TYPE, index, "signal_ids")
            null
        }
    }
    when (val value = map["origin"]) {
        null -> Unit
        is String -> TraceOrigin.of(value)?.let { origins += it }
            ?: run { problems += LabelProblem(LabelProblemKind.UNKNOWN_ORIGIN, index, value.take(DETAIL_CHARS)) }
        else -> problems += LabelProblem(LabelProblemKind.WRONG_TYPE, index, "origin")
    }
    if (from != null && from < 0) problems += LabelProblem(LabelProblemKind.NEGATIVE_TIME, index, "from_ms")
    if (to != null && to < 0) problems += LabelProblem(LabelProblemKind.NEGATIVE_TIME, index, "to_ms")
    if (from != null && to != null && to < from) problems += LabelProblem(LabelProblemKind.END_BEFORE_START, index)
    if (attack == true && signals != null && signals.isEmpty()) {
        problems += LabelProblem(LabelProblemKind.ATTACK_WITHOUT_SIGNAL, index)
    }
    if (problems.size != before || from == null || to == null || attack == null || signals == null) return null
    return CorpusLabel(from, to, attack, signals)
}

private fun long(map: Map<*, *>, field: String, index: Int, problems: MutableList<LabelProblem>): Long? =
    when (val value = map[field]) {
        null -> {
            problems += LabelProblem(LabelProblemKind.MISSING_FIELD, index, field)
            null
        }
        is Long -> value
        else -> {
            problems += LabelProblem(LabelProblemKind.WRONG_TYPE, index, field)
            null
        }
    }

private const val DETAIL_CHARS = 40
