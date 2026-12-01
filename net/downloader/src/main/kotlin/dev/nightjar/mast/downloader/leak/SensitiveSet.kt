package dev.nightjar.mast.downloader.leak

import java.util.Locale

/**
 * One in-memory snapshot of the values that no request may hold. It is built by
 * [SensitiveValuesProvider] and never written to disk, logged or sent.
 *
 * Numbers are kept in the normalized token form of the leak scanner (lower case, no leading
 * zeros), once as a decimal token and once as a hexadecimal token.
 */
public class SensitiveSet internal constructor(
    /** Decimal tokens and their kind. */
    internal val decimal: Map<String, LeakKind>,
    /** Hexadecimal tokens and their kind. */
    internal val hex: Map<String, LeakKind>,
    /** Decimal tokens of (physical cell identity, channel number) of one cell. */
    internal val pciArfcnPairs: Set<Pair<String, String>>,
    /** Cell keys in lower case. */
    internal val cellKeys: Set<String>,
    /** Absolute latitudes and longitudes of the location fixes, sorted. */
    private val coordinates: DoubleArray,
    /** Decimal tokens that are always allowed: the country codes (MCC) of the cells. */
    internal val allowedTokens: Set<String>,
    /** Values for the request log mask, longest values first. */
    internal val maskValues: List<String>,
    /** When the snapshot was built, on the monotonic clock of the provider, in milliseconds. */
    public val builtAtMonoMs: Long,
    /** Cells of the last 30 days that were not used, because there were more than the limit. */
    public val droppedCells: Int,
    /** Location fixes of the last 7 days that were not used, because there were more than the limit. */
    public val droppedFixes: Int,
) {
    /** Number of decimal and hexadecimal tokens. */
    public val tokenCount: Int get() = decimal.size + hex.size

    /** Number of coordinates (latitudes and longitudes) that are checked. */
    public val coordinateCount: Int get() = coordinates.size

    /**
     * True when a fix coordinate lies within one unit of the last digit of a token with [fractionDigits]
     * fraction digits, around [absValue]. This matches a coordinate that was rounded or cut to that
     * precision. Tokens without a fraction digit never match.
     */
    internal fun hasCoordinateNear(absValue: Double, fractionDigits: Int): Boolean {
        if (fractionDigits < 1 || !absValue.isFinite() || coordinates.isEmpty()) return false
        val digits = fractionDigits.coerceAtMost(Tokens.MAX_FRACTION_DIGITS)
        val window = POWERS_OF_TEN_DOWN[digits] + EPSILON
        val low = absValue - window
        // First index whose value is at least `low`.
        var lo = 0
        var hi = coordinates.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (coordinates[mid] < low) lo = mid + 1 else hi = mid
        }
        return lo < coordinates.size && coordinates[lo] <= absValue + window
    }

    internal companion object {
        /** 10 to the minus n, for n in 0..7. */
        private val POWERS_OF_TEN_DOWN = doubleArrayOf(1.0, 1e-1, 1e-2, 1e-3, 1e-4, 1e-5, 1e-6, 1e-7)

        /** Absorbs floating-point noise at the edge of the window. */
        private const val EPSILON = 1e-9
    }
}

/**
 * Collects the values of one snapshot. Only [SensitiveValuesProvider] uses it. The first kind
 * added for a token wins, so identifiers are added before cell values.
 */
internal class SensitiveSetBuilder {
    private val decimal = LinkedHashMap<String, LeakKind>()
    private val hex = LinkedHashMap<String, LeakKind>()
    private val pairs = HashSet<Pair<String, String>>()
    private val cellKeys = HashSet<String>()
    private val coordinates = ArrayList<Double>()
    private val allowed = HashSet<String>()
    private val mask = LinkedHashSet<String>()

    /** Adds a number of [kind], given as its decimal digits, in decimal and hexadecimal form. */
    fun addNumber(digits: String, kind: LeakKind) {
        val decimalForm = Tokens.decimalForm(digits) ?: return
        decimal.putIfAbsent(decimalForm, kind)
        Tokens.hexForm(decimalForm)?.let { hex.putIfAbsent(it, kind) }
        mask += decimalForm
    }

    /** Adds a non-negative number of [kind]. Negative values are not identifiers and are ignored. */
    fun addNumber(value: Long, kind: LeakKind) {
        if (value >= 0) addNumber(value.toString(), kind)
    }

    /** Adds the pair of a physical cell identity and a channel number of one cell. */
    fun addPciArfcn(pci: Int, arfcn: Int) {
        if (pci < 0 || arfcn < 0) return
        pairs += pci.toString() to arfcn.toString()
    }

    /** Adds a cell key. A blank key is ignored. */
    fun addCellKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return
        cellKeys += trimmed.lowercase(Locale.ROOT)
        mask += trimmed
    }

    /** Adds a latitude or longitude. A value that is not finite or out of range is ignored. */
    fun addCoordinate(value: Double, limit: Double): Boolean {
        if (!value.isFinite() || value < -limit || value > limit) return false
        coordinates += kotlin.math.abs(value)
        return true
    }

    /** Allows the country code [mcc] as a token. */
    fun allowCountryCode(mcc: Int) {
        if (mcc in 0..MAX_MCC) allowed += Tokens.normalize(mcc.toString())
    }

    fun build(builtAtMonoMs: Long, droppedCells: Int, droppedFixes: Int): SensitiveSet = SensitiveSet(
        decimal = HashMap(decimal),
        hex = HashMap(hex),
        pciArfcnPairs = HashSet(pairs),
        cellKeys = HashSet(cellKeys),
        coordinates = coordinates.toDoubleArray().also { it.sort() },
        allowedTokens = HashSet(allowed),
        maskValues = mask.sortedByDescending { it.length },
        builtAtMonoMs = builtAtMonoMs,
        droppedCells = droppedCells,
        droppedFixes = droppedFixes,
    )

    private companion object {
        const val MAX_MCC = 999
    }
}
