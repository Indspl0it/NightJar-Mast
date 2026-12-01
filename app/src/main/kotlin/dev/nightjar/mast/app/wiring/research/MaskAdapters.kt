package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSet
import dev.nightjar.mast.research.masks.data.DiagMask
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskTemplateFiles
import dev.nightjar.mast.research.masks.data.MaskTrial
import dev.nightjar.mast.research.masks.data.MaskTrialResult
import dev.nightjar.mast.research.masks.data.ObservedRates
import dev.nightjar.mast.research.masks.data.SsidRange
import dev.nightjar.mast.store.api.ModemRateRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nightjar.contract.v1.MaskSet
import java.io.File
import java.io.IOException
import dev.nightjar.mast.dal.registry.profile.LogCodeRange as ProfileLogCodeRange
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSets as DeviceMaskSets
import dev.nightjar.mast.research.masks.data.ProfileMaskSets as ResearchProfileMaskSets

/**
 * The mask sets of the device profile that matches this phone, as editor masks.
 *
 * A log code range that crosses an equipment ID is split at each equipment ID. An SSID range
 * longer than [SsidRange.MAX_SPAN] is split in parts. A level mask of null means all levels. A
 * value out of range is left out. A set with a base mask also holds the masks of its base set,
 * when the base is another set of the same profile.
 *
 * @param sets The profile mask sets, or null when no profile matches this phone. It can read
 *   files, so it runs on [io].
 */
class DeviceProfileMaskSets(
    private val io: CoroutineDispatcher,
    private val sets: () -> DeviceMaskSets?,
) : ResearchProfileMaskSets {
    override suspend fun maskSets(): Map<String, DiagMask> {
        val profile = withContext(io) { sets() } ?: return emptyMap()
        val byName = mapOf(MINIMAL to profile.minimal, STANDARD to profile.standard, RESEARCH to profile.research)
        return byName.mapValues { (name, set) ->
            val base = set.base?.takeIf { it != name }?.let { byName[it] }
            val own = toMask(name, set)
            if (base == null) own else (toMask(name, base) + own).copy(name = name).normalized()
        }
    }

    companion object {
        const val MINIMAL: String = "minimal"
        const val STANDARD: String = "standard"
        const val RESEARCH: String = "research"

        fun toMask(name: String, set: ProfileMaskSet): DiagMask {
            val logCodes = set.logCodes.flatMap(::logRanges)
            val ssids = set.ssidRanges.flatMap { ssidRanges(it.first, it.last, it.levelMask) } +
                set.ssids.flatMap { ssidRanges(it.ssid, it.ssid, it.levelMask) }
            return DiagMask(name = name, logCodes = logCodes, ssids = ssids).normalized()
        }

        private fun logRanges(range: ProfileLogCodeRange): List<LogCodeRange> {
            if (range.first !in 0..LogCodeRange.MAX_CODE || range.last !in 0..LogCodeRange.MAX_CODE) return emptyList()
            if (range.first > range.last) return emptyList()
            val out = ArrayList<LogCodeRange>()
            var start = range.first
            while (start <= range.last) {
                val equipmentEnd = (LogCodeRange.equipment(start) shl LogCodeRange.ITEM_BITS) or LogCodeRange.MAX_ITEM
                val end = minOf(equipmentEnd, range.last)
                out += LogCodeRange(start, end)
                start = end + 1
            }
            return out
        }

        private fun ssidRanges(first: Int, last: Int, levelMask: Long?): List<SsidRange> {
            if (first !in 0..SsidRange.MAX_SSID || last !in 0..SsidRange.MAX_SSID || first > last) return emptyList()
            val levels = levelMask?.let { (it and SsidRange.ALL_LEVELS.toLong()).toInt() } ?: SsidRange.ALL_LEVELS
            if (levels == 0) return emptyList()
            val out = ArrayList<SsidRange>()
            var start = first
            while (start <= last) {
                val end = minOf(last, start + SsidRange.MAX_SPAN - 1)
                out += SsidRange(start, end, levels)
                start = end + 1
            }
            return out
        }
    }
}

/**
 * The DIAG configuration templates that the OEM ships on the read-only partitions.
 *
 * It lists the `.cfg` files under [roots], at most [maxDepth] folders deep and at most [maxFiles]
 * files. It never follows a link out of the roots: a path whose canonical form is not under a
 * root is left out and is never read. It only reads.
 */
class PartitionMaskTemplates(
    private val roots: List<File>,
    private val io: CoroutineDispatcher,
    private val maxDepth: Int = MAX_DEPTH,
    private val maxFiles: Int = MAX_FILES,
) : MaskTemplateFiles {
    override suspend fun list(): List<String> = withContext(io) {
        val found = LinkedHashSet<String>()
        for (root in roots) {
            val base = canonical(root) ?: continue
            walk(base, base, 0, found)
            if (found.size >= maxFiles) break
        }
        found.toList()
    }

    override suspend fun read(path: String, maxBytes: Int): ByteArray? = withContext(io) {
        if (maxBytes <= 0 || !path.endsWith(CFG, ignoreCase = true)) return@withContext null
        val file = canonical(File(path)) ?: return@withContext null
        val inRoot = roots.any { root -> canonical(root)?.let { isUnder(file, it) } == true }
        if (!inRoot || !file.isFile) return@withContext null
        try {
            file.inputStream().use { input ->
                val buffer = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buffer, total, maxBytes - total)
                    if (read < 0) break
                    total += read
                }
                buffer.copyOf(total)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun walk(dir: File, root: File, depth: Int, found: MutableSet<String>) {
        if (depth > maxDepth || found.size >= maxFiles) return
        val children = try {
            dir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: return
        for (child in children.sortedBy { it.name }) {
            if (found.size >= maxFiles) return
            val real = canonical(child) ?: continue
            if (!isUnder(real, root)) continue
            when {
                real.isDirectory -> walk(real, root, depth + 1, found)
                real.isFile && real.name.endsWith(CFG, ignoreCase = true) -> found += real.path
            }
        }
    }

    private fun canonical(file: File): File? = try {
        file.canonicalFile
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun isUnder(file: File, root: File): Boolean =
        file.path == root.path || file.path.startsWith(root.path + File.separator)

    companion object {
        /** The read-only partitions where an OEM keeps DIAG configuration templates. */
        val DEFAULT_ROOTS: List<File> = listOf("/odm/etc", "/vendor/etc", "/product/etc", "/system_ext/etc").map(::File)

        const val MAX_DEPTH: Int = 4
        const val MAX_FILES: Int = 256
        private const val CFG = ".cfg"
    }
}

/**
 * The observed rate of each encrypted modem log code, in records per second, from the stored
 * 10-second rate rows of the last [windowMs]. Codes with no row are left out.
 *
 * @param rates The rate rows in `[fromMs, toMs)`.
 */
class StoredLogCodeRates(
    private val rates: suspend (fromMs: Long, toMs: Long) -> List<ModemRateRow>,
    private val wallMs: () -> Long,
    private val windowMs: Long = WINDOW_MS,
) : ObservedRates {
    override suspend fun perLogCode(): Map<Int, Double> {
        val now = wallMs()
        val seconds = windowMs / MS_PER_SECOND.toDouble()
        val counts = HashMap<Int, Long>()
        for (row in rates(now - windowMs, now)) {
            if (row.simId != ModemRateRow.MODEM_WIDE) continue
            val code = codeOf(row.msgClass) ?: continue
            counts[code] = (counts[code] ?: 0L) + row.count.coerceAtLeast(0)
        }
        return counts.mapValues { (_, count) -> count / seconds }
    }

    companion object {
        const val WINDOW_MS: Long = 5L * 60_000L
        private const val MS_PER_SECOND: Long = 1_000L
        private const val PREFIX = "meta_0x"
        private const val HEX = 16

        /** The log code of a `meta_0x<code>` class, or null for any other class. */
        fun codeOf(msgClass: String): Int? {
            if (!msgClass.startsWith(PREFIX)) return null
            val code = msgClass.substring(PREFIX.length).toIntOrNull(HEX) ?: return null
            return code.takeIf { it in 0..LogCodeRange.MAX_CODE }
        }
    }
}

/**
 * [MaskTrial] over the bridge mask commands.
 *
 * [apply] sends the profile mask set. The mask stays on, with no timer. [putBack] applies the
 * mask set of the bridge session again (the set that was on before), or asks the bridge to
 * restore the original modem mask when that fails. When the user does nothing, the bridge
 * restores the original mask when its session ends. Both steps run in [scope], so a caller that
 * goes away (the screen closes) does not cut a step in the middle. One step runs at a time.
 *
 * An applied set also goes to [onApplied], which keeps it across restarts, until [putBack] succeeds.
 *
 * A mask only changes which logs the modem sends. It does not change the radio.
 *
 * @param sendApply Sends `KIND_MASK_APPLY` for a named set.
 * @param restore Sends `KIND_MASK_RESTORE`.
 * @param sessionSet The mask set that is on before any trial: the one that [putBack] applies again.
 * @param onApplied Called after the bridge applied a set, so the next bridge session starts with it.
 * @param onPutBack Called after the original mask is back, so the next bridge session starts with the default set.
 */
class BridgeMaskTrial(
    private val sendApply: suspend (MaskSet) -> CommandOutcome,
    private val restore: suspend () -> CommandOutcome,
    private val sessionSet: () -> MaskSet,
    private val scope: CoroutineScope,
    private val onApplied: (MaskSet) -> Unit = {},
    private val onPutBack: () -> Unit = {},
) : MaskTrial {
    private val lock = Mutex()

    override val setNames: Set<String> = SETS.keys

    override suspend fun apply(setName: String): MaskTrialResult {
        val set = SETS[setName] ?: return MaskTrialResult.REFUSED
        return scope.async {
            lock.withLock {
                when (sendApply(set)) {
                    is CommandOutcome.Success -> {
                        onApplied(set)
                        MaskTrialResult.APPLIED
                    }
                    is CommandOutcome.Refused -> MaskTrialResult.REFUSED
                    else -> MaskTrialResult.FAILED
                }
            }
        }.await()
    }

    override suspend fun putBack(): MaskTrialResult = scope.async {
        lock.withLock {
            val session = sessionSet()
            val again = if (session in SETS.values) sendApply(session) else null
            if (again is CommandOutcome.Success || restore() is CommandOutcome.Success) {
                onPutBack()
                MaskTrialResult.PUT_BACK
            } else {
                MaskTrialResult.PUT_BACK_FAILED
            }
        }
    }.await()

    companion object {
        val SETS: Map<String, MaskSet> = mapOf(
            DeviceProfileMaskSets.MINIMAL to MaskSet.MASK_SET_MINIMAL,
            DeviceProfileMaskSets.STANDARD to MaskSet.MASK_SET_STANDARD,
            DeviceProfileMaskSets.RESEARCH to MaskSet.MASK_SET_RESEARCH,
        )
    }
}
