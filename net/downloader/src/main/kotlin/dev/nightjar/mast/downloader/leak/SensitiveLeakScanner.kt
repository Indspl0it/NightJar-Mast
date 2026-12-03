package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.LeakFinding
import dev.nightjar.mast.downloader.audit.OutgoingRequestView
import dev.nightjar.mast.downloader.audit.RequestLeakScanner
import dev.nightjar.mast.downloader.model.AllowList
import java.util.Locale

/**
 * The leak scanner for the request auditor. Before a request is sent it checks the path, the query
 * and the header values (all but the fixed `Host` and `User-Agent`) against the current
 * [SensitiveSet] and the active region file jobs:
 * - a region file request must name the region and build of an active region file job;
 * - no cell key, and no decimal or hexadecimal token of an identifier, a cell identity or an area
 *   code, may be in the request;
 * - the physical cell identity and the channel number of one cell may not both be in the request;
 * - no latitude or longitude of a recent fix may be in the request at 0.1 degree or finer.
 *
 * Country codes, and the numbers in the region and build of the active job, are allowed tokens. A match
 * blocks the request with `leak:<kind>`, see [LeakKind]. When there is no current snapshot, or the
 * active jobs cannot be read, the scanner throws, and the auditor blocks the request with
 * `leak_scanner_failed`.
 *
 * The scanner only reads. It never sends, writes or logs a value.
 */
public class SensitiveLeakScanner(
    private val values: SensitiveSetSource,
    private val activeJobs: ActiveRegionJobs,
    allowList: AllowList,
) : RequestLeakScanner {

    private val regionFiles = RegionPathCheck(allowList)

    override fun findLeak(request: OutgoingRequestView): LeakFinding? = scan(request)?.finding()

    /**
     * The kind of the first leak in [request], or null when it is clean. When more than one kind
     * matches, the kind that comes first in [LeakKind] is returned.
     */
    public fun scan(request: OutgoingRequestView): LeakKind? {
        val set = checkNotNull(values.snapshot()) { "The sensitive values are not loaded." }
        val jobs = activeJobs.current()

        val texts = scannedTexts(request)
        if (texts.any { it.length > Tokens.MAX_TEXT_LENGTH }) return LeakKind.TextTooLong

        val hits = ArrayList<LeakKind>()
        val allowed = HashSet(set.allowedTokens)
        when (val region = regionFiles.check(request.host, request.encodedPath, jobs)) {
            RegionPathCheck.Result.NotRegionFile -> Unit
            RegionPathCheck.Result.NotActive -> hits += LeakKind.RegionNotActive
            is RegionPathCheck.Result.Active -> allowed += region.allowedTokens
        }

        if (texts.any { text -> Tokens.cellKeyCandidates(text).any { it in set.cellKeys } }) hits += LeakKind.CellKey

        // Decimal tokens that are not allowed, with how often each one appears.
        val present = HashMap<String, Int>()
        for (text in texts) {
            for (run in Tokens.decimalRuns(text)) {
                val token = Tokens.normalize(run)
                if (token in allowed) continue
                set.decimal[token]?.let { hits += it }
                if (present.size < MAX_PRESENT_TOKENS || token in present) present[token] = (present[token] ?: 0) + 1
            }
            for (run in Tokens.hexRuns(text)) {
                val token = Tokens.normalize(run)
                if (token in allowed) continue
                set.hex[token]?.let { hits += it }
            }
        }
        if (present.size >= MAX_PRESENT_TOKENS) {
            // Too many numbers to check every pair: a request never needs this many.
            return LeakKind.TextTooLong
        }
        if (hasPair(set, present)) hits += LeakKind.PciArfcn

        val hasCoordinate = texts.any { text ->
            Tokens.coordinates(text).any { token -> set.hasCoordinateNear(token.absValue, token.fractionDigits) }
        }
        if (hasCoordinate) hits += LeakKind.Location

        return hits.minByOrNull { it.ordinal }
    }

    /** True when the tokens hold the physical cell identity and the channel number of one cell. */
    private fun hasPair(set: SensitiveSet, present: Map<String, Int>): Boolean {
        if (set.pciArfcnPairs.isEmpty()) return false
        for ((pci, pciCount) in present) {
            for (arfcn in present.keys) {
                if (pci == arfcn && pciCount < 2) continue
                if ((pci to arfcn) in set.pciArfcnPairs) return true
            }
        }
        return false
    }

    /** The texts that can carry a value: path, query and the header values other than `Host` and `User-Agent`. */
    private fun scannedTexts(request: OutgoingRequestView): List<String> = buildList {
        add(request.encodedPath)
        add(request.decodedPath)
        for ((name, value) in request.query) {
            add(name)
            add(value)
        }
        for ((name, value) in request.headers) {
            if (name.lowercase(Locale.ROOT) in FIXED_HEADERS) continue
            add(value)
        }
    }

    private companion object {
        /** Headers whose values the auditor fixes: the allow-listed host and the constant user agent. */
        val FIXED_HEADERS = setOf("host", "user-agent")

        /** The most distinct decimal tokens in one request. */
        const val MAX_PRESENT_TOKENS = 256
    }
}
