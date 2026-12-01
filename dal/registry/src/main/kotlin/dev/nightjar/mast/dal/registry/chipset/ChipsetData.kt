package dev.nightjar.mast.dal.registry.chipset

import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonLimits
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue

/**
 * The modem file tree that the probe lists for a chipset family, names only.
 *
 * @property defaultRoot The canonical absolute path of the root folder.
 * @property doNotOpen Folders under the root that the walk lists by name and never opens.
 */
data class EfsData(val defaultRoot: String, val doNotOpen: Set<String>)

/**
 * The modem log header that marks an uplink connection setup message, for the identity exposure
 * analyzer. A device profile can give its own [length]; this one is the family default.
 *
 * @property logCode The modem log code of the setup message, from 0 to 65535.
 * @property length The inner log length of the setup message, from 1 to 65535.
 * @property lengthVerifiedOn The device profile ids where [length] was checked on a phone. On any
 *   other phone of the family the length is the same value, used without a check.
 */
data class UplinkSetupLogData(val logCode: Int, val length: Int, val lengthVerifiedOn: Set<String> = emptySet())

/**
 * The facts of one chipset family, read from `chipsets/<chipset>.json`. No Kotlin code names a
 * chipset maker, a service number or a modem file path: it asks this data.
 *
 * @property chipset The family id. It is also the `chipset` value of the device profiles of the family.
 * @property modemBackend The id of the modem backend that supports the family, or null when no backend does.
 * @property fallbackProfile The id of the generic device profile of the family.
 * @property socManufacturers Whole values of the chipset maker property, in lower case.
 * @property socManufacturerContains Parts of the chipset maker property, in lower case.
 * @property diagQrtrService The QRTR service number of the diagnostic channel, or null.
 * @property coreQrtrServices QRTR service numbers that every supported modem of the family lists.
 * @property qrtrNames QRTR service number to its usual short name.
 * @property efs The modem file tree to list, or null when the family has none.
 * @property usesF3Map True when the modem logs of the family need an F3 map to be read.
 * @property uplinkSetupLog The log header of the uplink setup message, or null when the family has none.
 * @property unverifiedManufacturers Values of [socManufacturers] or [socManufacturerContains] that
 *   no one has checked on a phone. They match like the others; the data only marks them.
 */
data class ChipsetData(
    val chipset: String,
    val modemBackend: String?,
    val fallbackProfile: String,
    val socManufacturers: Set<String>,
    val socManufacturerContains: Set<String> = emptySet(),
    val diagQrtrService: Long? = null,
    val coreQrtrServices: Set<Long> = emptySet(),
    val qrtrNames: Map<Long, String> = emptyMap(),
    val efs: EfsData? = null,
    val usesF3Map: Boolean = false,
    val uplinkSetupLog: UplinkSetupLogData? = null,
    val unverifiedManufacturers: Set<String> = emptySet(),
) {
    /** True when a modem backend supports the family. */
    val hasModemBackend: Boolean get() = modemBackend != null

    /** True when [maker], the value of the chipset maker property, belongs to this family. */
    fun matchesMaker(maker: String?): Boolean {
        val text = maker?.trim()?.lowercase().orEmpty()
        if (text.isEmpty()) return false
        return text in socManufacturers || socManufacturerContains.any { it in text }
    }
}

/** The result of reading one chipset file. */
sealed interface ChipsetParse {
    /** The file is valid. */
    class Ok(val data: ChipsetData) : ChipsetParse

    /** The file is not valid. [problems] say why, one line each. */
    class Bad(val problems: List<String>) : ChipsetParse
}

/**
 * Reads one chipset file. The reading is strict like the device profile reading: an unknown key,
 * a wrong type, a value out of range or a repeated key makes the whole file bad. It never throws.
 */
object ChipsetDataParser {
    /** The largest chipset file, in bytes. */
    const val MAX_FILE_BYTES: Int = 64 * 1024

    private const val MAX_U32: Long = 0xFFFF_FFFFL
    private const val MAX_LIST: Int = 64
    private const val MAX_MAKERS: Int = 16
    private const val MAX_PATH_CHARS: Int = 256
    private const val MAX_NAME_CHARS: Int = 31
    private const val SCHEMA_VERSION: Long = 1

    /** The keys of the file, as in `schema/chipset.schema.json`. A unit test compares the two. */
    internal val KEYS = setOf(
        "\$schema", "schemaVersion", "chipset", "modem_backend", "fallback_profile", "soc_manufacturers",
        "soc_manufacturer_contains", "diag_qrtr_service", "core_qrtr_services", "qrtr_names", "efs", "uses_f3_map",
        "uplink_setup_log", "unverified_manufacturers", "notes",
    )
    private val REQUIRED = setOf("schemaVersion", "chipset", "fallback_profile", "soc_manufacturers")
    internal val EFS_KEYS = setOf("default_root", "do_not_open")
    internal val UPLINK_SETUP_KEYS = setOf("log_code", "length", "length_verified_on")
    private const val MAX_U16: Long = 0xFFFF
    private val ID = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
    /** The modem backends a chipset family can name. The framework backends are not among them. */
    private val BACKENDS = setOf(BackendIds.QUALCOMM, BackendIds.SAMSUNG, BackendIds.MEDIATEK)
    private val PATH = Regex("^(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+$")
    private val SERVICE_KEY = Regex("^[0-9]{1,10}$")
    private val SERVICE_NAME = Regex("^[a-z][a-z0-9_]{0,$MAX_NAME_CHARS}$")
    private val PARSER = JsonParser(JsonLimits(maxBytes = MAX_FILE_BYTES))

    /**
     * Reads [bytes]. When [expectedChipset] is not null, the `chipset` value must be the same (the
     * caller passes the file name without `.json`).
     */
    fun parse(bytes: ByteArray, expectedChipset: String? = null): ChipsetParse {
        val root = try {
            PARSER.parse(bytes)
        } catch (e: JsonParseException) {
            return ChipsetParse.Bad(listOf(e.message ?: "The file is not valid JSON."))
        }
        return read(root, expectedChipset)
    }

    /** Reads [text] with the same rules as [parse] for bytes. */
    fun parse(text: String, expectedChipset: String? = null): ChipsetParse {
        val root = try {
            PARSER.parse(text)
        } catch (e: JsonParseException) {
            return ChipsetParse.Bad(listOf(e.message ?: "The file is not valid JSON."))
        }
        return read(root, expectedChipset)
    }

    private fun read(root: JsonValue, expectedChipset: String?): ChipsetParse {
        val problems = ArrayList<String>()
        if (root !is JsonObject) return ChipsetParse.Bad(listOf("The file must hold one object."))
        root.members.keys.filter { it !in KEYS }.sorted().forEach { problems += "Unknown key: $it." }
        REQUIRED.filter { it !in root.members }.sorted().forEach { problems += "Missing key: $it." }

        val version = (root["schemaVersion"] as? JsonNumber)?.asLong
        if (root["schemaVersion"] != null && version != SCHEMA_VERSION) problems += "schemaVersion must be 1."

        val chipset = id(root["chipset"], "chipset", problems)
        if (chipset != null && expectedChipset != null && chipset != expectedChipset) {
            problems += "chipset is $chipset. It must match the file name: $expectedChipset."
        }
        val backend = when (val value = root["modem_backend"]) {
            null, JsonNull -> null
            is JsonString -> value.value.takeIf { it in BACKENDS }
                ?: run { problems += "modem_backend is not a known backend."; null }
            else -> { problems += "modem_backend must be a string or null."; null }
        }
        val fallback = id(root["fallback_profile"], "fallback_profile", problems)
        val makers = lowerStrings(root["soc_manufacturers"], "soc_manufacturers", 1, MAX_MAKERS, problems)
        val contains = lowerStrings(root["soc_manufacturer_contains"], "soc_manufacturer_contains", 2, MAX_MAKERS, problems)
        val diag = when (val value = root["diag_qrtr_service"]) {
            null, JsonNull -> null
            is JsonNumber -> value.asLong?.takeIf { it in 0..MAX_U32 }
                ?: run { problems += "diag_qrtr_service must be a number from 0 to 4294967295."; null }
            else -> { problems += "diag_qrtr_service must be a number or null."; null }
        }
        val core = services(root["core_qrtr_services"], problems)
        val names = serviceNames(root["qrtr_names"], problems)
        val efs = efs(root["efs"], problems)
        val usesF3Map = when (val value = root["uses_f3_map"]) {
            null -> false
            is JsonBoolean -> value.value
            else -> { problems += "uses_f3_map must be true or false."; false }
        }
        val uplinkSetupLog = uplinkSetupLog(root["uplink_setup_log"], problems)
        val unverified = lowerStrings(root["unverified_manufacturers"], "unverified_manufacturers", 2, MAX_MAKERS, problems)
        unverified.filter { it !in makers && it !in contains }.forEach {
            problems += "unverified_manufacturers value $it is not in soc_manufacturers or soc_manufacturer_contains."
        }

        if (problems.isNotEmpty() || chipset == null || fallback == null) {
            return ChipsetParse.Bad(problems.ifEmpty { listOf("The file is not valid.") })
        }
        return ChipsetParse.Ok(
            ChipsetData(
                chipset = chipset,
                modemBackend = backend,
                fallbackProfile = fallback,
                socManufacturers = makers,
                socManufacturerContains = contains,
                diagQrtrService = diag,
                coreQrtrServices = core,
                qrtrNames = names,
                efs = efs,
                usesF3Map = usesF3Map,
                uplinkSetupLog = uplinkSetupLog,
                unverifiedManufacturers = unverified,
            ),
        )
    }

    private fun id(value: JsonValue?, key: String, problems: MutableList<String>): String? {
        val text = (value as? JsonString)?.value
        if (text == null || text.length > MAX_ID_CHARS || !ID.matches(text)) {
            if (value != null) problems += "$key must be an id in lower case words joined by hyphens."
            return null
        }
        return text
    }

    private fun lowerStrings(
        value: JsonValue?,
        key: String,
        minChars: Int,
        max: Int,
        problems: MutableList<String>,
    ): Set<String> {
        if (value == null) return emptySet()
        val items = (value as? JsonArray)?.items
        if (items == null || items.size > max) {
            problems += "$key must be a list of at most $max strings."
            return emptySet()
        }
        val out = LinkedHashSet<String>()
        for (item in items) {
            val text = (item as? JsonString)?.value?.trim()?.lowercase()
            if (text == null || text.length < minChars || text.length > MAX_ID_CHARS) {
                problems += "$key must hold strings of $minChars to $MAX_ID_CHARS characters."
                return emptySet()
            }
            if (!out.add(text)) {
                problems += "$key has the value $text twice."
                return emptySet()
            }
        }
        return out
    }

    private fun services(value: JsonValue?, problems: MutableList<String>): Set<Long> {
        if (value == null) return emptySet()
        val items = (value as? JsonArray)?.items
        if (items == null || items.size > MAX_LIST) {
            problems += "core_qrtr_services must be a list of at most $MAX_LIST numbers."
            return emptySet()
        }
        val out = LinkedHashSet<Long>()
        for (item in items) {
            val number = (item as? JsonNumber)?.asLong?.takeIf { it in 0..MAX_U32 }
            if (number == null || !out.add(number)) {
                problems += "core_qrtr_services must hold different numbers from 0 to 4294967295."
                return emptySet()
            }
        }
        return out
    }

    private fun serviceNames(value: JsonValue?, problems: MutableList<String>): Map<Long, String> {
        if (value == null) return emptyMap()
        val members = (value as? JsonObject)?.members
        if (members == null || members.size > MAX_LIST) {
            problems += "qrtr_names must be an object with at most $MAX_LIST entries."
            return emptyMap()
        }
        val out = LinkedHashMap<Long, String>()
        for ((key, name) in members) {
            val number = if (SERVICE_KEY.matches(key)) key.toLongOrNull()?.takeIf { it <= MAX_U32 } else null
            val text = (name as? JsonString)?.value?.takeIf { SERVICE_NAME.matches(it) }
            if (number == null || text == null) {
                problems += "qrtr_names must map service numbers to short lower case names."
                return emptyMap()
            }
            out[number] = text
        }
        return out
    }

    private fun efs(value: JsonValue?, problems: MutableList<String>): EfsData? {
        if (value == null || value == JsonNull) return null
        val obj = value as? JsonObject
        if (obj == null) {
            problems += "efs must be an object or null."
            return null
        }
        obj.members.keys.filter { it !in EFS_KEYS }.sorted().forEach { problems += "Unknown key in efs: $it." }
        val root = (obj["default_root"] as? JsonString)?.value?.takeIf { isPath(it) }
        if (root == null) {
            problems += "efs.default_root must be a canonical absolute path."
            return null
        }
        val list = (obj["do_not_open"] as? JsonArray)?.items
        if (list == null || list.size > MAX_LIST) {
            problems += "efs.do_not_open must be a list of at most $MAX_LIST paths."
            return null
        }
        val folders = LinkedHashSet<String>()
        for (item in list) {
            val path = (item as? JsonString)?.value?.takeIf { isPath(it) }
            if (path == null || !folders.add(path)) {
                problems += "efs.do_not_open must hold different canonical absolute paths."
                return null
            }
            if (!path.startsWith("$root/")) {
                problems += "efs.do_not_open path $path is not under the root."
                return null
            }
        }
        return EfsData(root, folders)
    }

    private fun uplinkSetupLog(value: JsonValue?, problems: MutableList<String>): UplinkSetupLogData? {
        if (value == null || value == JsonNull) return null
        val obj = value as? JsonObject
        if (obj == null) {
            problems += "uplink_setup_log must be an object or null."
            return null
        }
        obj.members.keys.filter { it !in UPLINK_SETUP_KEYS }.sorted().forEach { problems += "Unknown key in uplink_setup_log: $it." }
        val code = (obj["log_code"] as? JsonNumber)?.asLong?.takeIf { it in 0..MAX_U16 }
        if (code == null) problems += "uplink_setup_log.log_code must be a number from 0 to 65535."
        val length = (obj["length"] as? JsonNumber)?.asLong?.takeIf { it in 1..MAX_U16 }
        if (length == null) problems += "uplink_setup_log.length must be a number from 1 to 65535."
        val verifiedOn = LinkedHashSet<String>()
        when (val list = obj["length_verified_on"]) {
            null -> Unit
            is JsonArray -> {
                if (list.items.size > MAX_LIST) problems += "uplink_setup_log.length_verified_on must hold at most $MAX_LIST ids."
                list.items.take(MAX_LIST).forEach { item ->
                    val id = (item as? JsonString)?.value?.takeIf { it.length <= MAX_ID_CHARS && ID.matches(it) }
                    if (id == null || !verifiedOn.add(id)) {
                        problems += "uplink_setup_log.length_verified_on must hold different profile ids."
                    }
                }
            }
            else -> problems += "uplink_setup_log.length_verified_on must be a list of profile ids."
        }
        if (code == null || length == null) return null
        return UplinkSetupLogData(code.toInt(), length.toInt(), verifiedOn)
    }

    private fun isPath(text: String): Boolean =
        text.length <= MAX_PATH_CHARS && PATH.matches(text) && text.split('/').none { it == "." || it == ".." }

    private const val MAX_ID_CHARS: Int = 64
}
