package dev.nightjar.mast.quality.static.maskbudget

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar

/** One DIAG message (MSG) entry: an inclusive SSID range and the log levels it turns on. */
internal data class SsidRange(val first: Int, val last: Int, val levelMask: Long) {
    /** True when the entry turns on every MSG level (low, medium, high, error, fatal). */
    val allLevels: Boolean get() = levelMask and ALL_LEVELS == ALL_LEVELS

    companion object {
        /** Bits 0 to 4 are the five MSG levels. */
        const val ALL_LEVELS: Long = 0x1F
    }
}

/** A device profile reduced to what the mask budget check needs. */
internal data class ProfileMasks(val profileId: String, val standard: List<SsidRange>)

/** A profile file that cannot be checked. The check fails on it: unknown never reads as within budget. */
internal class MaskSetException(message: String) : Exception(message)

/**
 * Reads the `standard` mask set of a device profile (JSON, which the YAML parser also reads).
 *
 * Follows the profile schema: `ssid_ranges` items have `first`, `last` and an optional
 * `level_mask`. `ssids` items have `ssid` and an optional `level_mask`. A missing `level_mask`
 * means all levels. Log codes are not MSG SSIDs and are not read.
 */
internal object MaskSetReader {

    private const val MAX_SSID = 65_535
    private const val MAX_U32 = 0xFFFF_FFFFL

    fun read(text: String, source: String): ProfileMasks {
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (error: YamlException) {
            throw MaskSetException("$source: not readable: ${error.message}")
        }
        if (root !is YamlMap) throw MaskSetException("$source: the profile is not a JSON object")
        val id = (field(root, "profile") as? YamlScalar)?.content?.takeIf { it.isNotBlank() }
            ?: throw MaskSetException("$source: no profile id")
        val maskSets = field(root, "mask_sets") as? YamlMap
            ?: throw MaskSetException("$source: no mask_sets object")
        val standard = field(maskSets, "standard") as? YamlMap
            ?: throw MaskSetException("$source: no standard mask set")
        return ProfileMasks(id, ranges(standard, "$source standard"))
    }

    private fun ranges(set: YamlMap, where: String): List<SsidRange> {
        val out = mutableListOf<SsidRange>()
        list(set, "ssid_ranges", where).forEachIndexed { i, item ->
            val map = item as? YamlMap ?: throw MaskSetException("$where ssid_ranges[$i]: not an object")
            val first = ssid(map, "first", "$where ssid_ranges[$i]")
            val last = ssid(map, "last", "$where ssid_ranges[$i]")
            if (last < first) throw MaskSetException("$where ssid_ranges[$i]: last $last is before first $first")
            out += SsidRange(first, last, levelMask(map, "$where ssid_ranges[$i]"))
        }
        list(set, "ssids", where).forEachIndexed { i, item ->
            val map = item as? YamlMap ?: throw MaskSetException("$where ssids[$i]: not an object")
            val value = ssid(map, "ssid", "$where ssids[$i]")
            out += SsidRange(value, value, levelMask(map, "$where ssids[$i]"))
        }
        return out
    }

    private fun list(map: YamlMap, key: String, where: String): List<YamlNode> = when (val node = field(map, key)) {
        null, is YamlNull -> emptyList()
        is YamlList -> node.items
        else -> throw MaskSetException("$where $key: not a list")
    }

    private fun ssid(map: YamlMap, key: String, where: String): Int {
        val value = number(map, key, where) ?: throw MaskSetException("$where: $key is missing")
        if (value !in 0..MAX_SSID) throw MaskSetException("$where: $key $value is not an SSID (0 to $MAX_SSID)")
        return value.toInt()
    }

    private fun levelMask(map: YamlMap, where: String): Long {
        val value = number(map, "level_mask", where) ?: return SsidRange.ALL_LEVELS
        if (value !in 0..MAX_U32) throw MaskSetException("$where: level_mask $value is not a 32-bit value")
        return value
    }

    private fun number(map: YamlMap, key: String, where: String): Long? {
        val node = field(map, key) ?: return null
        if (node is YamlNull) return null
        val text = (node as? YamlScalar)?.content ?: throw MaskSetException("$where: $key is not a number")
        return text.toLongOrNull() ?: throw MaskSetException("$where: $key \"$text\" is not a whole number")
    }

    private fun field(map: YamlMap, key: String): YamlNode? =
        map.entries.entries.firstOrNull { it.key.content == key }?.value
}
