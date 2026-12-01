package dev.nightjar.mast.downloader.audit

import okhttp3.Request

/**
 * The values that identify this phone or its user right now (subscriber and device identifiers,
 * serving cell identities, phone numbers). The leak scanner blocks any request that holds one of
 * them, and the request log masks them. Values shorter than [MIN_LENGTH] are ignored, because they
 * match tile numbers by chance.
 */
public fun interface SensitiveValues {
    public fun current(): Collection<String>

    public companion object {
        /** The shortest value that is checked. */
        public const val MIN_LENGTH: Int = 6

        /** The most values that are checked. More are not read. */
        public const val MAX_VALUES: Int = 256

        /** No known values. The identifier shape check still runs. */
        public val NONE: SensitiveValues = SensitiveValues { emptyList() }
    }
}

/** A leak scanner result: a short code for the `blocked_reason` column. */
public class LeakFinding(public val code: String) {
    init {
        require(CODE.matches(code)) { "A leak code is 1 to 40 characters of a-z, 0-9 and underscore" }
    }

    private companion object {
        val CODE = Regex("[a-z0-9_]{1,40}")
    }
}

/**
 * The hook for more leak checks. The auditor calls each scanner for every request that passed the
 * host, path, method, body and header rules. A scanner that returns a finding, or throws, blocks
 * the request.
 */
public fun interface RequestLeakScanner {
    public fun findLeak(request: OutgoingRequestView): LeakFinding?
}

/** The parts of an outgoing request a leak scanner can see, in encoded and decoded form. */
public class OutgoingRequestView internal constructor(
    public val host: String,
    public val encodedPath: String,
    /** The path with percent escapes decoded. */
    public val decodedPath: String,
    /** Decoded query names and values. A missing value is an empty string. */
    public val query: List<Pair<String, String>>,
    public val headers: List<Pair<String, String>>,
) {
    /** Every text of the request a scanner should check. */
    public fun texts(): List<String> = buildList {
        add(host)
        add(encodedPath)
        add(decodedPath)
        for ((name, value) in query) {
            add(name)
            add(value)
        }
        for ((name, value) in headers) {
            add(name)
            add(value)
        }
    }

    internal companion object {
        fun of(request: Request): OutgoingRequestView {
            val url = request.url
            val query = (0 until url.querySize).map { i ->
                url.queryParameterName(i) to
                    url.queryParameterValue(i).orEmpty()
            }
            return OutgoingRequestView(
                host = url.host,
                encodedPath = url.encodedPath,
                decodedPath = url.pathSegments.joinToString(separator = "/", prefix = "/"),
                query = query,
                headers = request.headers.map { (name, value) -> name to value },
            )
        }
    }
}

/**
 * The shapes of user data that never belong in a map-tile request, and the built-in check that
 * looks for them. Tile coordinates have at most 5 digits and city numbers are short, so a run of
 * 10 or more digits is an identifier (subscriber or device identity, SIM serial, phone number). A
 * decimal with 4 or more fraction digits is a coordinate.
 */
internal object IdentifierShapes {
    const val SHAPE_CODE: String = "identifier_shape"
    const val KNOWN_CODE: String = "known_identifier"

    val longDigitRun: Regex = Regex("[0-9]{10,}")
    val coordinate: Regex = Regex("(?<![0-9.])-?[0-9]{1,3}\\.[0-9]{4,}(?![0-9])")

    fun hasShape(text: String): Boolean = longDigitRun.containsMatchIn(text) || coordinate.containsMatchIn(text)

    /** The values from [values] that are long enough to check, longest first, at most [SensitiveValues.MAX_VALUES]. */
    fun usable(values: Collection<String>): List<String> = values.asSequence()
        .take(SensitiveValues.MAX_VALUES)
        .filter { it.length >= SensitiveValues.MIN_LENGTH }
        .distinct()
        .sortedByDescending { it.length }
        .toList()

    /** The built-in check: a known value first, then an identifier shape. Null when the request is clean. */
    fun find(view: OutgoingRequestView, known: List<String>): LeakFinding? {
        val texts = view.texts()
        if (known.isNotEmpty() && texts.any { text -> known.any { text.contains(it, ignoreCase = true) } }) {
            return LeakFinding(KNOWN_CODE)
        }
        if (texts.any(::hasShape)) return LeakFinding(SHAPE_CODE)
        return null
    }
}
