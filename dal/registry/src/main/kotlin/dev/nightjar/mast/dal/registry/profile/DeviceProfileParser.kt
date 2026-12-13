package dev.nightjar.mast.dal.registry.profile

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonLimits
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonPointer
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue

/** The result of [DeviceProfileParser.parse]. */
sealed interface ProfileParseResult {
    /** The file is a valid profile. */
    data class Parsed(val profile: DeviceProfile) : ProfileParseResult

    /** The file is not a valid profile. [problems] is never empty. */
    data class Invalid(val problems: List<ProfileProblem>) : ProfileParseResult
}

/**
 * The keys that one JSON object of the schema allows and requires.
 *
 * @property allowed Every key the object may have. Other keys are errors.
 * @property required The keys the object must have.
 * @property ignored Keys that earlier builds wrote and that no build reads now. The parser skips them
 *   without a problem, as the bridge does, so one profile file loads the same in the app and in the
 *   bridge. They are not part of the schema.
 */
internal data class ObjectKeys(
    val allowed: Set<String>,
    val required: Set<String>,
    val ignored: Set<String> = emptySet(),
)

/**
 * The key sets of every object in `schema/device-profile.schema.json`. A unit test compares each
 * set with the schema file, so the parser and the schema cannot drift apart.
 */
internal object ProfileKeys {
    val TOP: ObjectKeys = ObjectKeys(
        allowed = setOf(
            "\$schema", "schemaVersion", "profile", "version", "match", "chipset", "backend", "oem_extension",
            "tier_hint", "transports", "qrtr_services", "qdb", "ota_logs", "ota_rats", "mask_sets", "nv_allowlist",
            "backup_partitions", "gps_conf", "mcfg_image_roots", "unsupported_requests", "qrtr_not_on_modem",
            "modem_fs_partitions", "oem",
            "quirks", "modem_subsystems", "unsupported_capabilities", "uplink_setup_length",
        ),
        required = setOf(
            "schemaVersion", "profile", "version", "match", "chipset", "backend", "transports", "qrtr_services",
            "qdb", "ota_logs", "mask_sets", "nv_allowlist", "backup_partitions", "gps_conf", "oem", "quirks",
        ),
        // Earlier profiles carry the netfilter log group numbers. No build reads them now.
        ignored = setOf("nflog_groups"),
    )
    val MATCH: ObjectKeys = all("manufacturer", "model", "fingerprint_prefix")
    val TRANSPORTS: ObjectKeys = ObjectKeys(
        allowed = setOf("diag", "diag_cmd", "log_order", "known_modem_clients", "dci"),
        required = setOf("diag"),
    )
    val DIAG_CMD: ObjectKeys = all("svc", "version", "node", "port")
    val MODEM_CLIENT: ObjectKeys = ObjectKeys(
        allowed = setOf("name", "process", "uid", "verified_on"),
        required = setOf("name", "process"),
    )
    val DCI: ObjectKeys = all("version", "port")
    val UNSUPPORTED_CAPABILITY: ObjectKeys = all("id", "reason")
    val OTA_RATS: ObjectKeys = ObjectKeys(setOf("lte", "gsm", "umts", "nr"), emptySet())
    val QDB: ObjectKeys = all("source", "path", "f3_map", "qdbs")
    val QDB_ENTRY: ObjectKeys = ObjectKeys(setOf("guid", "sha256", "build_id", "role"), setOf("guid", "sha256"))
    val MASK_SETS: ObjectKeys = all("minimal", "standard", "research")
    val MASK_SET: ObjectKeys = ObjectKeys(setOf("base", "ssid_ranges", "ssids", "log_codes", "mtrace_clients"), emptySet())
    val SSID_RANGE: ObjectKeys = ObjectKeys(setOf("first", "last", "level_mask"), setOf("first", "last"))
    val SSID: ObjectKeys = ObjectKeys(setOf("ssid", "level_mask"), setOf("ssid"))
    val LOG_CODE: ObjectKeys = all("first", "last")
    val MTRACE_CLIENT: ObjectKeys = all("client", "level_mask")
    val NV_ITEM: ObjectKeys = ObjectKeys(
        allowed = setOf("path", "encoding", "max_bytes", "writable", "applies", "revert"),
        required = setOf("path", "encoding", "max_bytes", "applies", "revert"),
    )
    val GPS_CONF: ObjectKeys =
        ObjectKeys(setOf("path", "verified", "role", "selinux_label", "applies"), setOf("path"))

    private fun all(vararg keys: String): ObjectKeys = ObjectKeys(keys.toSet(), keys.toSet())
}

/**
 * Turns the bytes of one profile file into a [DeviceProfile], with the checks of
 * `schema/device-profile.schema.json`: required and unknown keys, types, patterns, lengths, numeric
 * ranges, enum values and unique items. It adds the checks that safe use needs and the schema cannot
 * state: allow-list paths are unique, and every range has `first <= last`.
 *
 * Cross-file checks (match overlap, F3 map present) belong to the profile
 * linter, which [DeviceProfileLoader] runs after this parser.
 *
 * It never throws: bad input of any kind gives [ProfileParseResult.Invalid].
 */
object DeviceProfileParser {
    /** The only schema version this parser accepts. */
    const val SCHEMA_VERSION: Int = 1

    /** The largest profile file, in bytes. */
    const val MAX_PROFILE_BYTES: Int = JsonLimits.DEFAULT_MAX_BYTES

    /** At most this many problems are reported for one file. */
    const val MAX_PROBLEMS: Int = 50

    /** Parses one profile file. [file] names the file in problem messages. */
    fun parse(file: String, bytes: ByteArray): ProfileParseResult {
        val json = try {
            PARSER.parse(bytes)
        } catch (e: JsonParseException) {
            val message = e.message ?: "The file is not valid JSON."
            return ProfileParseResult.Invalid(listOf(ProfileProblem(file, "", message)))
        }
        return parse(file, json)
    }

    /** Checks an already parsed JSON document. */
    internal fun parse(file: String, json: JsonValue): ProfileParseResult {
        val c = Checker(file)
        val root = c.obj(json, "", ProfileKeys.TOP) ?: return c.invalid()
        val m = root.members
        m["\$schema"]?.let { c.string(it, "/\$schema", minLength = 0) }
        val schemaVersion = c.integer(m["schemaVersion"], "/schemaVersion", 0, Int.MAX_VALUE.toLong())
        if (schemaVersion != null && schemaVersion != SCHEMA_VERSION.toLong()) {
            c.fail("/schemaVersion", "The schema version must be $SCHEMA_VERSION.")
        }
        val profileId = c.string(m["profile"], "/profile", pattern = ID)
        val version = c.integer(m["version"], "/version", 1, MAX_PROFILE_VERSION)
        val match = parseMatch(c, m["match"])
        val chipset = c.string(m["chipset"], "/chipset", pattern = TOKEN)
        val backend = c.string(m["backend"], "/backend", pattern = TOKEN)
        val oemExtension = c.string(m["oem_extension"], "/oem_extension", pattern = TOKEN)
        val tierHint = c.string(m["tier_hint"], "/tier_hint", pattern = TOKEN)
        val transports = parseTransports(c, m["transports"])
        val qrtrServices = c.u32Map(m["qrtr_services"], "/qrtr_services", MAX_QRTR_SERVICES)
        val qdb = parseQdb(c, m["qdb"])
        val otaLogs = c.enumValue(m["ota_logs"], "/ota_logs", OtaLogs.entries) { it.jsonName }
        // Optional: per network type values. Absent means every type takes the value of ota_logs.
        val otaRats = m["ota_rats"]?.let { parseOtaRats(c, it) } ?: emptyMap()
        val maskSets = parseMaskSets(c, m["mask_sets"])
        val nvAllowList = parseNvAllowList(c, m["nv_allowlist"])
        val partitions = m["backup_partitions"]
        val backupPartitions = c.array(partitions, "/backup_partitions", maxItems = 32, unique = true) { v, p ->
            c.string(v, p, pattern = PARTITION)
        }
        val gpsConf = c.array(m["gps_conf"], "/gps_conf", maxItems = 16) { v, p -> parseGpsConf(c, v, p) }
        val oem = parseOem(c, m["oem"])
        val quirks = c.array(m["quirks"], "/quirks", maxItems = 32, unique = true) { v, p ->
            c.string(v, p, pattern = TOKEN)
        }
        // Optional: an absent list means no restart is known to be a modem restart.
        val rawSubsystems = m["modem_subsystems"]
        val modemSubsystems = if (rawSubsystems == null) {
            emptyList()
        } else {
            c.array(rawSubsystems, "/modem_subsystems", maxItems = MAX_MODEM_SUBSYSTEMS, unique = true) { v, p ->
                c.string(v, p, pattern = TOKEN)
            }
        }
        // Optional: request kinds the firmware refuses, and services the modem node does not offer.
        // Absent means none.
        val unsupportedRequests = m["unsupported_requests"]?.let { raw ->
            c.array(raw, "/unsupported_requests", maxItems = MAX_LISTED_NAMES, unique = true) { v, p ->
                c.enumValue(v, p, ProfileRequest.entries) { it.jsonName }
            }
        } ?: emptyList()
        val qrtrNotOnModem = m["qrtr_not_on_modem"]?.let { raw ->
            c.array(raw, "/qrtr_not_on_modem", maxItems = MAX_LISTED_NAMES, unique = true) { v, p ->
                c.string(v, p, pattern = TOKEN)
            }
        } ?: emptyList()
        val uplinkSetupLength = c.integer(m["uplink_setup_length"], "/uplink_setup_length", 1, U16_MAX)
        val unsupportedCapabilities = m["unsupported_capabilities"]?.let { parseUnsupportedCapabilities(c, it) }
            ?: emptyList()
        m["modem_fs_partitions"]?.let { raw ->
            c.array(raw, "/modem_fs_partitions", maxItems = MAX_MODEM_FS_PARTITIONS, unique = true) { v, p ->
                c.string(v, p, pattern = PARTITION)
            }
        }
        if (c.problems.isNotEmpty()) return c.invalid()
        return ProfileParseResult.Parsed(
            DeviceProfile(
                schemaVersion = schemaVersion?.toInt() ?: return c.invalid(),
                profile = profileId ?: return c.invalid(),
                version = version?.toInt() ?: return c.invalid(),
                match = match ?: return c.invalid(),
                chipset = chipset ?: return c.invalid(),
                backend = backend ?: return c.invalid(),
                oemExtension = oemExtension,
                tierHint = tierHint,
                transports = transports ?: return c.invalid(),
                qrtrServices = qrtrServices ?: return c.invalid(),
                qdb = qdb ?: return c.invalid(),
                otaLogs = otaLogs ?: return c.invalid(),
                maskSets = maskSets ?: return c.invalid(),
                nvAllowList = nvAllowList ?: return c.invalid(),
                backupPartitions = backupPartitions ?: return c.invalid(),
                gpsConf = gpsConf ?: return c.invalid(),
                oem = oem ?: return c.invalid(),
                quirks = quirks ?: return c.invalid(),
                modemSubsystems = modemSubsystems ?: return c.invalid(),
                unsupportedRequests = unsupportedRequests,
                qrtrNotOnModem = qrtrNotOnModem,
                uplinkSetupLength = uplinkSetupLength?.toInt(),
                unsupportedCapabilities = unsupportedCapabilities,
                otaRats = otaRats,
            ),
        )
    }

    /** Reads `ota_rats`: the log state of single network types. Returns null when the object is bad. */
    private fun parseOtaRats(c: Checker, v: JsonValue): Map<OtaRat, OtaLogs>? {
        val o = c.obj(v, "/ota_rats", ProfileKeys.OTA_RATS) ?: return null
        val out = LinkedHashMap<OtaRat, OtaLogs>()
        for (rat in OtaRat.entries) {
            val value = o.members[rat.jsonName] ?: continue
            val state = c.enumValue(value, JsonPointer.child("/ota_rats", rat.jsonName), OtaLogs.entries) { it.jsonName }
            if (state != null) out[rat] = state
        }
        return out
    }

    /** Reads `unsupported_capabilities`. Each capability ID occurs once. Returns null when any item is bad. */
    private fun parseUnsupportedCapabilities(c: Checker, v: JsonValue): List<ProfileUnsupportedCapability>? {
        val seen = HashSet<String>()
        return c.array(v, "/unsupported_capabilities", maxItems = MAX_UNSUPPORTED_CAPABILITIES) { item, p ->
            val o = c.obj(item, p, ProfileKeys.UNSUPPORTED_CAPABILITY) ?: return@array null
            val id = c.string(o.members["id"], JsonPointer.child(p, "id"), pattern = CAPABILITY_ID)
            val reason = c.enumValue(
                o.members["reason"],
                JsonPointer.child(p, "reason"),
                UnsupportedReason.entries,
            ) { it.jsonName }
            if (id != null && !seen.add(id)) {
                c.fail(JsonPointer.child(p, "id"), "This capability occurs more than once.")
                return@array null
            }
            ProfileUnsupportedCapability(id ?: return@array null, reason ?: return@array null)
        }
    }

    private fun parseMatch(c: Checker, v: JsonValue?): ProfileMatch? {
        val o = c.obj(v, "/match", ProfileKeys.MATCH) ?: return null
        val manufacturer = c.string(o.members["manufacturer"], "/match/manufacturer")
        val rawModels = o.members["model"]
        val models = c.array(rawModels, "/match/model", minItems = 1, maxItems = 32, unique = true) { item, p ->
            c.string(item, p)
        }
        val rawPrefixes = o.members["fingerprint_prefix"]
        val prefixes = c.array(rawPrefixes, "/match/fingerprint_prefix", maxItems = 32, unique = true) { item, p ->
            c.string(item, p)
        }
        return ProfileMatch(manufacturer ?: return null, models ?: return null, prefixes ?: return null)
    }

    private fun parseTransports(c: Checker, v: JsonValue?): ProfileTransports? {
        val o = c.obj(v, "/transports", ProfileKeys.TRANSPORTS) ?: return null
        val m = o.members
        val diag = c.string(m["diag"], "/transports/diag", pattern = TOKEN)
        val diagCmd = m["diag_cmd"]?.let { raw ->
            val d = c.obj(raw, "/transports/diag_cmd", ProfileKeys.DIAG_CMD) ?: return@let null
            val svc = c.u32(d.members["svc"], "/transports/diag_cmd/svc")
            val ver = c.u32(d.members["version"], "/transports/diag_cmd/version")
            val node = c.u32(d.members["node"], "/transports/diag_cmd/node")
            val port = c.u32(d.members["port"], "/transports/diag_cmd/port")
            if (svc == null || ver == null || node == null || port == null) {
                null
            } else {
                DiagCmdEndpoint(svc, ver, node, port)
            }
        }
        val dci = m["dci"]?.let { raw ->
            val d = c.obj(raw, "/transports/dci", ProfileKeys.DCI) ?: return@let null
            val ver = c.u32(d.members["version"], "/transports/dci/version")
            val port = c.u32(d.members["port"], "/transports/dci/port")
            if (ver == null || port == null) null else DciEndpoint(ver, port)
        }
        val logOrder = if (m.containsKey("log_order")) {
            c.array(m["log_order"], "/transports/log_order", maxItems = 8, unique = true) { item, p ->
                c.string(item, p, pattern = TOKEN)
            }
        } else {
            emptyList()
        }
        val clients = if (m.containsKey("known_modem_clients")) {
            c.array(m["known_modem_clients"], "/transports/known_modem_clients", maxItems = 64) { item, p ->
                val client = c.obj(item, p, ProfileKeys.MODEM_CLIENT) ?: return@array null
                val name = c.string(client.members["name"], JsonPointer.child(p, "name"), pattern = TOKEN)
                val process = c.string(client.members["process"], JsonPointer.child(p, "process"))
                val uid = if (client.members.containsKey("uid")) {
                    c.u32(client.members["uid"], JsonPointer.child(p, "uid")) ?: return@array null
                } else {
                    null
                }
                val verifiedOn = if (client.members.containsKey("verified_on")) {
                    val vp = JsonPointer.child(p, "verified_on")
                    c.array(client.members["verified_on"], vp, maxItems = 8, unique = true) { s, sp ->
                        c.string(s, sp)
                    } ?: return@array null
                } else {
                    emptyList()
                }
                if (name == null || process == null) null else KnownModemClient(name, process, uid, verifiedOn)
            }
        } else {
            emptyList()
        }
        // A present but invalid optional endpoint already added a problem, so null here is safe.
        return ProfileTransports(diag ?: return null, diagCmd, dci, logOrder ?: return null, clients ?: return null)
    }

    private fun parseQdb(c: Checker, v: JsonValue?): ProfileQdb? {
        val o = c.obj(v, "/qdb", ProfileKeys.QDB) ?: return null
        val m = o.members
        val source = c.enumValue(m["source"], "/qdb/source", QdbSource.entries) { it.jsonName }
        val path = c.string(m["path"], "/qdb/path", pattern = QDB_PATH)
        val f3Map = c.string(m["f3_map"], "/qdb/f3_map", pattern = ID)
        val qdbs = c.array(m["qdbs"], "/qdb/qdbs", minItems = 1, maxItems = 8, unique = true) { item, p ->
            val e = c.obj(item, p, ProfileKeys.QDB_ENTRY) ?: return@array null
            val guid = c.string(e.members["guid"], JsonPointer.child(p, "guid"), pattern = GUID)
            val sha = c.string(e.members["sha256"], JsonPointer.child(p, "sha256"), pattern = SHA256)
            val buildId = c.string(e.members["build_id"], JsonPointer.child(p, "build_id"))
            val role = c.enumValue(e.members["role"], JsonPointer.child(p, "role"), QdbRole.entries) { it.jsonName }
            if (guid == null || sha == null) null else QdbEntry(guid, sha, buildId, role)
        }
        return ProfileQdb(source ?: return null, path ?: return null, f3Map ?: return null, qdbs ?: return null)
    }

    private fun parseMaskSets(c: Checker, v: JsonValue?): ProfileMaskSets? {
        val o = c.obj(v, "/mask_sets", ProfileKeys.MASK_SETS) ?: return null
        val minimal = parseMaskSet(c, o.members["minimal"], "/mask_sets/minimal")
        val standard = parseMaskSet(c, o.members["standard"], "/mask_sets/standard")
        val research = parseMaskSet(c, o.members["research"], "/mask_sets/research")
        return ProfileMaskSets(minimal ?: return null, standard ?: return null, research ?: return null)
    }

    private fun parseMaskSet(c: Checker, v: JsonValue?, p: String): ProfileMaskSet? {
        if (v == null) return null
        val o = c.obj(v, p, ProfileKeys.MASK_SET) ?: return null
        if (o.members.isEmpty()) {
            c.fail(p, "A mask set needs at least one key.")
            return null
        }
        val m = o.members
        val base = c.string(m["base"], JsonPointer.child(p, "base"), pattern = TOKEN)
        val ranges = optionalArray(c, m, "ssid_ranges", p, maxItems = 64, unique = false) { item, ip ->
            val r = c.obj(item, ip, ProfileKeys.SSID_RANGE) ?: return@optionalArray null
            val first = c.integer(r.members["first"], JsonPointer.child(ip, "first"), 0, U16_MAX)
            val last = c.integer(r.members["last"], JsonPointer.child(ip, "last"), 0, U16_MAX)
            val level = c.u32(r.members["level_mask"], JsonPointer.child(ip, "level_mask"))
            if (first == null || last == null) return@optionalArray null
            if (first > last) {
                c.fail(ip, "The first SSID must not be greater than the last SSID.")
                return@optionalArray null
            }
            SsidRange(first.toInt(), last.toInt(), level)
        }
        val ssids = optionalArray(c, m, "ssids", p, maxItems = 256, unique = true) { item, ip ->
            val s = c.obj(item, ip, ProfileKeys.SSID) ?: return@optionalArray null
            val ssid = c.integer(s.members["ssid"], JsonPointer.child(ip, "ssid"), 0, U16_MAX)
            val level = c.u32(s.members["level_mask"], JsonPointer.child(ip, "level_mask"))
            if (ssid == null) null else SsidEntry(ssid.toInt(), level)
        }
        val codes = optionalArray(c, m, "log_codes", p, maxItems = 256, unique = false) { item, ip ->
            val r = c.obj(item, ip, ProfileKeys.LOG_CODE) ?: return@optionalArray null
            val first = c.integer(r.members["first"], JsonPointer.child(ip, "first"), 0, U16_MAX)
            val last = c.integer(r.members["last"], JsonPointer.child(ip, "last"), 0, U16_MAX)
            if (first == null || last == null) return@optionalArray null
            if (first > last) {
                c.fail(ip, "The first log code must not be greater than the last log code.")
                return@optionalArray null
            }
            LogCodeRange(first.toInt(), last.toInt())
        }
        val seenClients = HashSet<Int>()
        val clients = optionalArray(c, m, "mtrace_clients", p, maxItems = 256, unique = false) { item, ip ->
            val e = c.obj(item, ip, ProfileKeys.MTRACE_CLIENT) ?: return@optionalArray null
            val client = c.integer(e.members["client"], JsonPointer.child(ip, "client"), 0, U16_MAX)
            val level = c.integer(e.members["level_mask"], JsonPointer.child(ip, "level_mask"), 0, U16_MAX)
            if (client == null || level == null) return@optionalArray null
            if (!seenClients.add(client.toInt())) {
                c.fail(ip, "Each Mtrace client must appear once.")
                return@optionalArray null
            }
            MtraceClientLevel(client.toInt(), level.toInt())
        }
        return ProfileMaskSet(base, ranges ?: return null, ssids ?: return null, codes ?: return null, clients ?: return null)
    }

    private fun <T> optionalArray(
        c: Checker,
        members: Map<String, JsonValue>,
        key: String,
        parent: String,
        maxItems: Int,
        unique: Boolean,
        item: (JsonValue, String) -> T?,
    ): List<T>? {
        val raw = members[key] ?: return emptyList()
        return c.array(raw, JsonPointer.child(parent, key), maxItems = maxItems, unique = unique, item = item)
    }

    private fun parseNvAllowList(c: Checker, v: JsonValue?): List<ProfileNvItem>? {
        val items = c.array(v, "/nv_allowlist", maxItems = 64) { item, p ->
            val o = c.obj(item, p, ProfileKeys.NV_ITEM) ?: return@array null
            val m = o.members
            val path = c.string(m["path"], JsonPointer.child(p, "path"), minLength = 2, pattern = NV_PATH)
            val encoding = c.string(m["encoding"], JsonPointer.child(p, "encoding"), pattern = TOKEN)
            val maxBytes = c.integer(m["max_bytes"], JsonPointer.child(p, "max_bytes"), 1, MAX_NV_BYTES)
            val writable = if (m.containsKey("writable")) {
                c.bool(m["writable"], JsonPointer.child(p, "writable"))
            } else {
                true
            }
            val applies = c.enumValue(m["applies"], JsonPointer.child(p, "applies"), NvApplies.entries) { it.jsonName }
            val revert = c.enumValue(m["revert"], JsonPointer.child(p, "revert"), NvRevert.entries) { it.jsonName }
            if (path == null || encoding == null || maxBytes == null || writable == null || applies == null ||
                revert == null
            ) {
                return@array null
            }
            ProfileNvItem(path, encoding, maxBytes.toInt(), writable, applies, revert)
        } ?: return null
        val seen = HashSet<String>()
        items.forEachIndexed { index, item ->
            if (!seen.add(item.path)) {
                val pointer = JsonPointer.child(JsonPointer.child("/nv_allowlist", index), "path")
                c.fail(pointer, "This path occurs more than once in the allow-list.")
            }
        }
        return items
    }

    private fun parseGpsConf(c: Checker, v: JsonValue, p: String): GpsConfFile? {
        if (v is JsonString) {
            val path = c.string(v, p, minLength = 2, pattern = ABS_PATH) ?: return null
            return GpsConfFile(path, verified = false)
        }
        if (v !is JsonObject) {
            c.fail(p, "Must be a path string or an object with a path.")
            return null
        }
        val o = c.obj(v, p, ProfileKeys.GPS_CONF) ?: return null
        val path = c.string(o.members["path"], JsonPointer.child(p, "path"), minLength = 2, pattern = ABS_PATH)
        val verified = if (o.members.containsKey("verified")) {
            c.bool(o.members["verified"], JsonPointer.child(p, "verified"))
        } else {
            false
        }
        val role = if (o.members.containsKey("role")) {
            c.enumValue(o.members["role"], JsonPointer.child(p, "role"), GpsConfRole.entries) { it.jsonName }
        } else {
            GpsConfRole.HAL_GPS
        }
        val label = if (o.members.containsKey("selinux_label")) {
            c.string(o.members["selinux_label"], JsonPointer.child(p, "selinux_label"), pattern = SELINUX_FILE_LABEL)
                ?: return null
        } else {
            null
        }
        val applies = if (o.members.containsKey("applies")) {
            c.enumValue(o.members["applies"], JsonPointer.child(p, "applies"), GpsConfApplies.entries) { it.jsonName }
        } else {
            GpsConfApplies.REBOOT
        }
        return GpsConfFile(
            path = path ?: return null,
            verified = verified ?: return null,
            role = role ?: return null,
            selinuxLabel = label,
            applies = applies ?: return null,
        )
    }

    private fun parseOem(c: Checker, v: JsonValue?): Map<String, Map<String, OemValue>>? {
        val extensions = c.namedMap(v, "/oem", maxProperties = 8) { ext, extPointer ->
            c.namedMap(ext, extPointer, maxProperties = 32) { value, valuePointer ->
                when (value) {
                    is JsonObject -> c.u32Map(value, valuePointer, maxProperties = 64)?.let { OemValue.Ids(it) }

                    is JsonArray -> c.array(value, valuePointer, maxItems = 64) { s, sp -> c.string(s, sp) }
                        ?.let { OemValue.Texts(it) }

                    else -> {
                        c.fail(valuePointer, "Must be an object of ids or a list of strings.")
                        null
                    }
                }
            }
        }
        return extensions
    }

    /** Collects problems for one file and offers checked readers for each schema type. */
    private class Checker(private val file: String) {
        val problems = ArrayList<ProfileProblem>()

        fun fail(pointer: String, message: String) {
            if (problems.size < MAX_PROBLEMS) problems += ProfileProblem(file, pointer, message)
        }

        fun invalid(): ProfileParseResult.Invalid {
            if (problems.isEmpty()) problems += ProfileProblem(file, "", "The profile is not complete.")
            return ProfileParseResult.Invalid(problems.toList())
        }

        /** Reads an object. Reports unknown and missing keys. A null [v] was already reported. */
        fun obj(v: JsonValue?, p: String, keys: ObjectKeys): JsonObject? {
            if (v == null) return null
            if (v !is JsonObject) {
                fail(p, "Must be an object.")
                return null
            }
            for (key in v.members.keys) {
                if (key !in keys.allowed && key !in keys.ignored) fail(JsonPointer.child(p, key), "This key is not allowed here.")
            }
            for (key in keys.required) {
                if (key !in v.members) fail(p, "The required key \"$key\" is missing.")
            }
            return v
        }

        fun string(
            v: JsonValue?,
            p: String,
            minLength: Int = 1,
            maxLength: Int = MAX_TEXT_LENGTH,
            pattern: Regex? = null,
        ): String? {
            if (v == null) return null
            if (v !is JsonString) {
                fail(p, "Must be a string.")
                return null
            }
            val length = v.value.codePointCount(0, v.value.length)
            if (length < minLength || length > maxLength) {
                fail(p, "Must have $minLength to $maxLength characters.")
                return null
            }
            if (pattern != null && !pattern.matches(v.value)) {
                fail(p, "Has characters or a form that the schema does not allow.")
                return null
            }
            return v.value
        }

        fun integer(v: JsonValue?, p: String, min: Long, max: Long): Long? {
            if (v == null) return null
            val value = (v as? JsonNumber)?.asLong
            if (value == null || value < min || value > max) {
                fail(p, "Must be a whole number from $min to $max.")
                return null
            }
            return value
        }

        fun u32(v: JsonValue?, p: String): Long? = integer(v, p, 0, U32_MAX)

        fun bool(v: JsonValue?, p: String): Boolean? {
            if (v == null) return null
            if (v !is JsonBoolean) {
                fail(p, "Must be true or false.")
                return null
            }
            return v.value
        }

        fun <E> enumValue(v: JsonValue?, p: String, values: List<E>, name: (E) -> String): E? {
            if (v == null) return null
            val text = (v as? JsonString)?.value
            val found = values.firstOrNull { name(it) == text }
            if (found == null) fail(p, "Must be one of: ${values.joinToString(", ") { name(it) }}.")
            return found
        }

        /** Reads an array. Returns null when the array or any item is bad; each problem is reported. */
        fun <T> array(
            v: JsonValue?,
            p: String,
            minItems: Int = 0,
            maxItems: Int,
            unique: Boolean = false,
            item: (JsonValue, String) -> T?,
        ): List<T>? {
            if (v == null) return null
            if (v !is JsonArray) {
                fail(p, "Must be a list.")
                return null
            }
            if (v.items.size < minItems || v.items.size > maxItems) {
                fail(p, "Must have $minItems to $maxItems items.")
                return null
            }
            if (unique) {
                val seen = HashSet<JsonValue>()
                v.items.forEachIndexed { index, value ->
                    if (!seen.add(value)) fail(JsonPointer.child(p, index), "This item occurs more than once.")
                }
            }
            var allGood = true
            val out = ArrayList<T>(v.items.size)
            v.items.forEachIndexed { index, value ->
                val parsed = item(value, JsonPointer.child(p, index))
                if (parsed == null) allGood = false else out += parsed
            }
            return if (allGood) out else null
        }

        /** Reads an object whose keys are tokens and whose values [value] reads. */
        fun <T> namedMap(
            v: JsonValue?,
            p: String,
            maxProperties: Int,
            value: (JsonValue, String) -> T?,
        ): Map<String, T>? {
            if (v == null) return null
            if (v !is JsonObject) {
                fail(p, "Must be an object.")
                return null
            }
            if (v.members.size > maxProperties) {
                fail(p, "Must have at most $maxProperties keys.")
                return null
            }
            var allGood = true
            val out = LinkedHashMap<String, T>()
            for ((key, raw) in v.members) {
                val pointer = JsonPointer.child(p, key)
                if (!TOKEN.matches(key)) {
                    fail(pointer, "The key has characters or a form that the schema does not allow.")
                    allGood = false
                    continue
                }
                val parsed = value(raw, pointer)
                if (parsed == null) allGood = false else out[key] = parsed
            }
            return if (allGood) out else null
        }

        fun u32Map(v: JsonValue?, p: String, maxProperties: Int): Map<String, Long>? =
            namedMap(v, p, maxProperties) { raw, pointer -> u32(raw, pointer) }
    }

    private val PARSER = JsonParser(JsonLimits(maxBytes = MAX_PROFILE_BYTES))
    private const val MAX_TEXT_LENGTH = 256
    private const val MAX_PROFILE_VERSION = 1_000_000L
    private const val MAX_QRTR_SERVICES = 64
    private const val MAX_NV_BYTES = 65_536L
    private const val U16_MAX = 65_535L
    private const val U32_MAX = 4_294_967_295L

    private val ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private const val MAX_MODEM_SUBSYSTEMS = 8
    private const val MAX_LISTED_NAMES = 16
    private const val MAX_UNSUPPORTED_CAPABILITIES = 64
    private val CAPABILITY_ID = Regex("^(sys|obs|ctl|ctx|oem|data|future)(\\.[a-z0-9_]+)+$")
    private val TOKEN = Regex("^[a-z][a-z0-9_]{0,63}$")
    private val QDB_PATH = Regex("^(?!.*\\.\\.)[A-Za-z0-9_./-]+$")
    private val GUID = Regex("^[0-9a-f]{32}$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val NV_PATH = Regex("^(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+$")
    private val ABS_PATH = Regex("^/(?!.*\\.\\.)[A-Za-z0-9_./-]+$")
    private val SELINUX_FILE_LABEL = Regex("^u:object_r:[a-z0-9_]{1,64}:s0$")
    private val PARTITION = Regex("^[A-Za-z0-9_-]{1,32}$")
    private const val MAX_MODEM_FS_PARTITIONS = 8
}
