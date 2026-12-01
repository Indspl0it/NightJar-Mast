package dev.nightjar.mast.dal.registry.lint

import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * Lints device profiles and F3 maps together.
 *
 * The JSON schemas check the shape of one file. This linter adds the checks that a schema cannot
 * express, and repeats the few shape checks that radio safety depends on, so that a file that was
 * never run through a schema validator is still safe to refuse or use:
 *
 * - Every `nv_allowlist` entry has `encoding`, `applies` and `revert`, a canonical path and no
 *   repeated path.
 * - `qdb.f3_map` names an F3 map that exists and has no lint errors. The main database digest of
 *   the profile is in the `qdb_match.qdb_sha256` list of that map.
 * - Database GUIDs are unique and exactly one database has the role main.
 * - Every SHA-256 digest has 64 and every GUID 32 lower case hexadecimal characters, as in the
 *   schema.
 * - Every `unsupported_capabilities` entry has a valid capability `id` and an allowed `reason`, and no
 *   capability ID occurs twice.
 * - Mask ranges (`log_codes`, `ssid_ranges`) have first not after last, are sorted by first and do
 *   not overlap.
 * - `schemaVersion` is 1 and `version` is from 1 to 1000000, in profiles and maps.
 * - No two profiles can select the same phone with equal priority (see `checkOverlappingMatches`).
 * - F3 rules: unique ids, `file`, `pattern` and `verified` present and valid, argument positions
 *   from 0 to 31, `values` and `{"arg": ...}` name declared arguments, `within_ms` from 1 to 60000,
 *   exactly one of `emit` and `enrich`, `emit.type` is a body type of the normalized event, every
 *   field key (of `emit`, and of `enrich` against the type of its target) is a field of that body,
 *   enum field values are value names of that enum, `enrich.of` names an emit rule.
 * - Duplicate JSON keys, duplicate file names, duplicate profile and map ids.
 *
 * Every error names the file and a JSON Pointer into it. A file with any error must not be used.
 * A profile that refers to a map with errors also gets an error, because the map is not usable.
 *
 * The linter is pure and has no state, so one instance can be shared between threads.
 */
public class ProfileLinter(
    private val contract: EventContract = WireEventContract,
    private val parser: JsonParser = JsonParser(),
) {
    /** Lints [profiles] (files from `devices/`) and [maps] (files from `f3maps/`) as one set. */
    public fun lint(profiles: List<LintSource>, maps: List<LintSource>): LintReport {
        val errors = ArrayList<LintError>()
        checkDuplicateFileNames(profiles + maps, errors)

        val mapInfos = maps.mapNotNull { source -> parse(source, errors)?.let { lintMap(source.name, it, errors) } }
        checkDuplicateIds(mapInfos.map { it.file to it.id }, "/map", LintRule.DUPLICATE_MAP_ID, "map", errors)

        val failedFiles = errors.mapTo(HashSet()) { it.file }
        val mapIndex = MapIndex(
            usable = mapInfos
                .filter { it.file !in failedFiles }
                .mapNotNull { info -> info.id?.let { it to info } }
                .toMap(),
            allIds = mapInfos.mapNotNullTo(HashSet()) { it.id },
        )

        val profileInfos = profiles.mapNotNull { source ->
            parse(source, errors)?.let { lintProfile(source.name, it, mapIndex, errors) }
        }
        checkDuplicateIds(
            profileInfos.map { it.file to it.id },
            "/profile",
            LintRule.DUPLICATE_PROFILE_ID,
            "profile",
            errors,
        )
        checkOverlappingMatches(profileInfos, errors)

        val sorted = errors.distinct().sortedWith(compareBy({ it.file }, { it.pointer }, { it.message }))
        return LintReport(sorted, (profiles + maps).map { it.name })
    }

    // ---------------------------------------------------------------------------------------------
    // Files

    private fun checkDuplicateFileNames(sources: List<LintSource>, errors: MutableList<LintError>) {
        sources.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach { name ->
            errors += LintError(name, "", LintRule.DUPLICATE_FILE, "Two or more input files have this name.")
        }
    }

    /** Parses one file. Reports parse errors (duplicate keys among them) and a root that is not an object. */
    private fun parse(source: LintSource, errors: MutableList<LintError>): JsonObject? {
        val value = try {
            parser.parse(source.bytes)
        } catch (e: JsonParseException) {
            val rule = if (e.kind == JsonErrorKind.DUPLICATE_KEY) LintRule.DUPLICATE_KEY else LintRule.JSON_SYNTAX
            val where = if (e.line > 0) " Line ${e.line}, column ${e.column}." else ""
            errors += LintError(source.name, e.pointer, rule, "The file is not valid JSON. ${e.reason}$where")
            return null
        }
        if (value !is JsonObject) {
            errors += LintError(source.name, "", LintRule.MISSING_OR_WRONG_TYPE, "The file must contain a JSON object.")
            return null
        }
        return value
    }

    private fun checkDuplicateIds(
        fileAndId: List<Pair<String, String?>>,
        pointer: String,
        rule: LintRule,
        noun: String,
        errors: MutableList<LintError>,
    ) {
        fileAndId.filter { it.second != null }.groupBy({ it.second!! }, { it.first }).forEach { (id, files) ->
            files.distinct().forEach { file ->
                // Two inputs with one file name are already a duplicate-file error.
                val others = files.filter { it != file }.distinct().sorted()
                if (others.isNotEmpty()) {
                    val names = others.joinToString(", ")
                    errors += LintError(file, pointer, rule, "Another file uses the same $noun id \"$id\": $names.")
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // F3 maps

    private class MapInfo(val file: String, val id: String?, val digests: Set<String>)

    private class MapIndex(val usable: Map<String, MapInfo>, val allIds: Set<String>)

    private fun lintMap(file: String, root: JsonObject, errors: MutableList<LintError>): MapInfo {
        val f = FileErrors(file, errors)
        checkVersions(f, root)

        val id = when (val value = root["map"]) {
            is JsonString -> if (ID_PATTERN.matches(value.value)) {
                value.value
            } else {
                f.add("/map", LintRule.MAP_ID, "The map id \"${value.value}\" is not valid. $ID_FORMAT")
                null
            }

            null -> {
                f.add("/map", LintRule.MAP_ID, "The map has no map id.")
                null
            }

            else -> {
                f.add("/map", LintRule.MAP_ID, "The map id must be a string.")
                null
            }
        }

        val digests = HashSet<String>()
        f.obj(root, "", "qdb_match")?.let { match ->
            f.str(match, "/qdb_match", "build_prefix")
            f.arr(match, "/qdb_match", "qdb_sha256")?.let { list ->
                if (list.items.isEmpty()) {
                    f.add(
                        "/qdb_match/qdb_sha256",
                        LintRule.MISSING_OR_WRONG_TYPE,
                        "The list needs at least one digest.",
                    )
                }
                list.items.forEachIndexed { i, item ->
                    checkSha256(f, "/qdb_match/qdb_sha256/$i", item)?.let { digests += it }
                }
            }
        }

        f.arr(root, "", "rules")?.let { lintRules(f, it) }
        return MapInfo(file, id, digests)
    }

    /** What the enrich pass needs from one enrich rule. */
    private class EnrichRule(
        val index: Int,
        val ownId: String?,
        val target: String,
        val fields: JsonObject?,
        val values: JsonObject?,
    )

    private fun lintRules(f: FileErrors, rules: JsonArray) {
        val firstIndexOfId = HashMap<String, Int>()
        // Rule id to its emit type. The value is null when the type is missing or unknown.
        val emitTypeById = HashMap<String, String?>()
        val enrichRules = ArrayList<EnrichRule>()

        rules.items.forEachIndexed { i, item ->
            val at = "/rules/$i"
            if (item !is JsonObject) {
                f.add(at, LintRule.MISSING_OR_WRONG_TYPE, "A rule must be an object.")
                return@forEachIndexed
            }
            val id = f.str(item, at, "id")
            if (id != null) {
                val first = firstIndexOfId.putIfAbsent(id, i)
                if (first != null) {
                    f.add("$at/id", LintRule.DUPLICATE_RULE_ID, "Rule $first already uses the id \"$id\".")
                }
            }
            f.str(item, at, "file", LintRule.RULE_SHAPE)
            f.str(item, at, "pattern", LintRule.RULE_SHAPE)
            f.str(item, at, "verified", LintRule.RULE_SHAPE)?.let { verified ->
                if (verified !in VERIFIED_VALUES) {
                    val allowed = VERIFIED_VALUES.joinToString()
                    f.add("$at/verified", LintRule.RULE_SHAPE, "verified must be one of $allowed.")
                }
            }
            val args = lintArgs(f, at, item)
            val values = lintValues(f, at, item, args)

            val emit = item["emit"]
            val enrich = item["enrich"]
            when {
                emit != null && enrich != null ->
                    f.add(at, LintRule.EMIT_OR_ENRICH, "A rule must have emit or enrich, not both.")

                emit == null && enrich == null ->
                    f.add(at, LintRule.EMIT_OR_ENRICH, "A rule must have emit or enrich.")
            }
            if (emit != null) {
                val type = lintEmit(f, at, emit, args, values)
                if (id != null && id !in emitTypeById) emitTypeById[id] = type
            }
            if (enrich != null) {
                lintEnrich(f, "$at/enrich", enrich, args)?.let { (target, fields) ->
                    enrichRules += EnrichRule(i, id, target, fields, values)
                }
            }
        }

        enrichRules.forEach { rule ->
            val ruleAt = "/rules/${rule.index}"
            when {
                rule.target == rule.ownId ->
                    f.add("$ruleAt/enrich/of", LintRule.ENRICH_TARGET, "A rule cannot enrich itself.")

                rule.target !in emitTypeById ->
                    f.add(
                        "$ruleAt/enrich/of",
                        LintRule.ENRICH_TARGET,
                        "No rule with emit in this map has the id \"${rule.target}\".",
                    )

                else -> {
                    // A target without a valid emit type already has its own error.
                    val type = emitTypeById[rule.target]
                    if (type != null && rule.fields != null) {
                        checkFields(f, "$ruleAt/enrich/fields", ruleAt, type, rule.fields, rule.values)
                    }
                }
            }
        }
    }

    /** Checks `args` (name to argument position 0 to 31) and returns the declared names. */
    private fun lintArgs(f: FileErrors, at: String, rule: JsonObject): Set<String> {
        if (rule["args"] == null) return emptySet()
        val args = f.obj(rule, at, "args", LintRule.RULE_SHAPE) ?: return emptySet()
        args.members.forEach { (name, value) ->
            val index = (value as? JsonNumber)?.asLong
            if (index == null || index !in 0..MAX_ARG_INDEX) {
                f.add(
                    JsonPointer.child("$at/args", name),
                    LintRule.RULE_SHAPE,
                    "The argument position must be a whole number from 0 to $MAX_ARG_INDEX.",
                )
            }
        }
        return args.members.keys
    }

    /** Checks `values` (argument name to a table of raw value to result). Returns the object. */
    private fun lintValues(f: FileErrors, at: String, rule: JsonObject, args: Set<String>): JsonObject? {
        if (rule["values"] == null) return null
        val values = f.obj(rule, at, "values", LintRule.RULE_SHAPE) ?: return null
        values.members.forEach { (name, table) ->
            val tableAt = JsonPointer.child("$at/values", name)
            if (name !in args) {
                f.add(tableAt, LintRule.ARG_REFERENCE, "\"$name\" is not an argument in args.")
            }
            if (table !is JsonObject) {
                f.add(tableAt, LintRule.RULE_SHAPE, "A value table must be an object.")
                return@forEach
            }
            table.members.keys.forEach { raw ->
                if (!RAW_VALUE_PATTERN.matches(raw)) {
                    f.add(
                        JsonPointer.child(tableAt, raw),
                        LintRule.RULE_SHAPE,
                        "A raw value must be a decimal number with 1 to 10 digits.",
                    )
                }
            }
        }
        return values
    }

    /** Checks the `emit` of the rule at [ruleAt]. Returns its type when it is a known body type. */
    private fun lintEmit(
        f: FileErrors,
        ruleAt: String,
        emit: JsonValue,
        args: Set<String>,
        values: JsonObject?,
    ): String? {
        val at = "$ruleAt/emit"
        if (emit !is JsonObject) {
            f.add(at, LintRule.MISSING_OR_WRONG_TYPE, "emit must be an object.")
            return null
        }
        val type = f.str(emit, at, "type")
        val fields = f.obj(emit, at, "fields")
        fields?.let { checkArgReferences(f, "$at/fields", it, args) }
        if (type == null) return null
        if (contract.fieldsOf(type) == null) {
            f.add("$at/type", LintRule.UNKNOWN_EVENT_TYPE, "\"$type\" is not a body type of the normalized event.")
            return null
        }
        fields?.let { checkFields(f, "$at/fields", ruleAt, type, it, values) }
        return type
    }

    /** Checks `enrich`. Returns its target id and fields, or null when `of` is not usable. */
    private fun lintEnrich(
        f: FileErrors,
        at: String,
        enrich: JsonValue,
        args: Set<String>,
    ): Pair<String, JsonObject?>? {
        if (enrich !is JsonObject) {
            f.add(at, LintRule.MISSING_OR_WRONG_TYPE, "enrich must be an object.")
            return null
        }
        f.int(enrich, at, "within_ms", LintRule.RULE_SHAPE)?.let { ms ->
            if (ms !in 1..MAX_WITHIN_MS) {
                f.add("$at/within_ms", LintRule.RULE_SHAPE, "within_ms must be from 1 to $MAX_WITHIN_MS.")
            }
        }
        val fields = f.obj(enrich, at, "fields", LintRule.RULE_SHAPE)
        if (fields != null) {
            if (fields.members.isEmpty()) {
                f.add("$at/fields", LintRule.RULE_SHAPE, "enrich needs at least one field.")
            }
            checkArgReferences(f, "$at/fields", fields, args)
        }
        val target = f.str(enrich, at, "of") ?: return null
        return target to fields
    }

    /** Every `{"arg": name}` in a field value must name an argument in `args`. */
    private fun checkArgReferences(f: FileErrors, at: String, fields: JsonObject, args: Set<String>) {
        fields.members.forEach { (name, value) ->
            if (value !is JsonObject) return@forEach
            val ref = value["arg"] ?: return@forEach
            val refAt = JsonPointer.child(JsonPointer.child(at, name), "arg")
            if (ref !is JsonString) {
                f.add(refAt, LintRule.ARG_REFERENCE, "arg must be an argument name.")
            } else if (ref.value !in args) {
                f.add(refAt, LintRule.ARG_REFERENCE, "\"${ref.value}\" is not an argument in args.")
            }
        }
    }

    /**
     * Checks field names against the body type [type], and enum values against the value names of
     * the field. A constant must be a value name. An argument reference with a value table must map
     * every raw value to a value name. [ruleAt] is the pointer of the rule, for value table errors.
     */
    private fun checkFields(
        f: FileErrors,
        at: String,
        ruleAt: String,
        type: String,
        fields: JsonObject,
        values: JsonObject?,
    ) {
        val known = contract.fieldsOf(type) ?: return
        fields.members.forEach { (name, value) ->
            val fieldAt = JsonPointer.child(at, name)
            if (name !in known) {
                f.add(fieldAt, LintRule.UNKNOWN_EVENT_FIELD, "\"$name\" is not a field of $type.")
                return@forEach
            }
            val names = contract.enumValuesOf(type, name) ?: return@forEach
            when (value) {
                is JsonString -> when {
                    value.value !in names -> f.add(
                        fieldAt,
                        LintRule.UNKNOWN_ENUM_VALUE,
                        "\"${value.value}\" is not a value of $type.$name.",
                    )

                    value.value.endsWith(UNSPECIFIED_SUFFIX) ->
                        f.add(fieldAt, LintRule.UNKNOWN_ENUM_VALUE, unspecifiedMessage(value.value))
                }

                is JsonObject -> {
                    val arg = (value["arg"] as? JsonString)?.value ?: return@forEach
                    val table = values?.get(arg) as? JsonObject ?: return@forEach
                    table.members.forEach { (raw, result) ->
                        val resultAt = JsonPointer.child(JsonPointer.child("$ruleAt/values", arg), raw)
                        val text = (result as? JsonString)?.value
                        when {
                            text == null || text !in names -> f.add(
                                resultAt,
                                LintRule.UNKNOWN_ENUM_VALUE,
                                "The result must be a value name of $type.$name.",
                            )

                            text?.endsWith(UNSPECIFIED_SUFFIX) == true ->
                                f.add(resultAt, LintRule.UNKNOWN_ENUM_VALUE, unspecifiedMessage(text.orEmpty()))
                        }
                    }
                }

                is JsonArray ->
                    f.add(fieldAt, LintRule.UNKNOWN_ENUM_VALUE, "An enum field value must not be a list.")

                else ->
                    f.add(fieldAt, LintRule.UNKNOWN_ENUM_VALUE, "The value must be a value name of $type.$name.")
            }
        }
    }

    /**
     * The zero value of a protobuf enum means "unknown". A map must not state "unknown" as a fact,
     * so a rule that has no value leaves the field out instead.
     */
    private fun unspecifiedMessage(name: String): String =
        "\"$name\" means unknown. Leave the field out instead of setting it to unknown."

    /** Checks `schemaVersion` (must be 1) and `version` (1 to 1000000). */
    private fun checkVersions(f: FileErrors, root: JsonObject) {
        f.int(root, "", "schemaVersion", LintRule.FILE_VERSION)?.let { v ->
            if (v != SCHEMA_VERSION) {
                f.add("/schemaVersion", LintRule.FILE_VERSION, "schemaVersion must be $SCHEMA_VERSION.")
            }
        }
        f.int(root, "", "version", LintRule.FILE_VERSION)?.let { v ->
            if (v !in 1..MAX_VERSION) {
                f.add("/version", LintRule.FILE_VERSION, "version must be from 1 to $MAX_VERSION.")
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Device profiles

    private class MatchInfo(val manufacturer: String, val models: List<String>, val prefixes: List<String>)

    private class ProfileInfo(val file: String, val id: String?, val match: MatchInfo?)

    private fun lintProfile(
        file: String,
        root: JsonObject,
        maps: MapIndex,
        errors: MutableList<LintError>,
    ): ProfileInfo {
        val f = FileErrors(file, errors)
        checkVersions(f, root)
        val id = checkProfileId(f, root)
        checkNvAllowlist(f, root)
        checkUnsupportedCapabilities(f, root)
        checkQdb(f, root, maps)
        checkMaskSets(f, root)
        val match = readMatch(f, root)
        return ProfileInfo(file, id, match)
    }

    private fun checkProfileId(f: FileErrors, root: JsonObject): String? {
        val value = root["profile"]
        if (value == null) {
            f.add("/profile", LintRule.PROFILE_ID, "The profile has no profile id.")
            return null
        }
        if (value !is JsonString) {
            f.add("/profile", LintRule.PROFILE_ID, "The profile id must be a string.")
            return null
        }
        val id = value.value
        if (!ID_PATTERN.matches(id)) {
            f.add("/profile", LintRule.PROFILE_ID, "The profile id \"$id\" is not valid. $ID_FORMAT")
            return null
        }
        val baseName = f.file.substringAfterLast('/').substringAfterLast('\\').removeSuffix(JSON_SUFFIX)
        if (id != baseName) {
            f.add("/profile", LintRule.PROFILE_ID, "The profile id \"$id\" must be the file name \"$baseName\".")
        }
        return id
    }

    private fun checkNvAllowlist(f: FileErrors, root: JsonObject) {
        val list = f.arr(root, "", "nv_allowlist") ?: return
        val firstIndexOfPath = HashMap<String, Int>()

        list.items.forEachIndexed { i, item ->
            val at = "/nv_allowlist/$i"
            if (item !is JsonObject) {
                f.add(at, LintRule.NV_ALLOWLIST_ENTRY, "An nv_allowlist entry must be an object.")
                return@forEachIndexed
            }
            val encoding = nvText(f, item, at, "encoding")
            if (encoding != null && !TOKEN_PATTERN.matches(encoding)) {
                f.add(
                    "$at/encoding",
                    LintRule.NV_ALLOWLIST_ENTRY,
                    "The encoding \"$encoding\" is not valid. $TOKEN_FORMAT",
                )
            }
            nvText(f, item, at, "applies")?.let { applies ->
                if (applies !in APPLIES_VALUES) {
                    val allowed = APPLIES_VALUES.joinToString()
                    f.add("$at/applies", LintRule.NV_ALLOWLIST_ENTRY, "applies must be one of $allowed.")
                }
            }
            nvText(f, item, at, "revert")?.let { revert ->
                if (revert !in REVERT_VALUES) {
                    val allowed = REVERT_VALUES.joinToString()
                    f.add("$at/revert", LintRule.NV_ALLOWLIST_ENTRY, "revert must be one of $allowed.")
                }
            }

            val path = nvText(f, item, at, "path") ?: return@forEachIndexed
            if (!NV_PATH_PATTERN.matches(path)) {
                f.add(
                    "$at/path",
                    LintRule.NV_ALLOWLIST_ENTRY,
                    "The path \"$path\" is not canonical. Start with a slash. Use no empty, dot or dot-dot parts.",
                )
                return@forEachIndexed
            }
            val first = firstIndexOfPath.putIfAbsent(path, i)
            if (first != null) {
                f.add("$at/path", LintRule.NV_ALLOWLIST_ENTRY, "Entry $first already allows this path.")
            }
        }
    }

    /** Checks the optional `unsupported_capabilities` list. An absent list is fine. */
    private fun checkUnsupportedCapabilities(f: FileErrors, root: JsonObject) {
        val value = root["unsupported_capabilities"] ?: return
        if (value !is JsonArray) {
            f.add(
                "/unsupported_capabilities",
                LintRule.UNSUPPORTED_CAPABILITY,
                "unsupported_capabilities must be a list.",
            )
            return
        }
        val firstIndexOfId = HashMap<String, Int>()
        value.items.forEachIndexed { i, item ->
            val at = "/unsupported_capabilities/$i"
            if (item !is JsonObject) {
                f.add(at, LintRule.UNSUPPORTED_CAPABILITY, "An unsupported_capabilities entry must be an object.")
                return@forEachIndexed
            }
            item.members.keys.filter { it != "id" && it != "reason" }.forEach { key ->
                f.add("$at/$key", LintRule.UNSUPPORTED_CAPABILITY, "The key \"$key\" is not allowed here.")
            }
            when (val reason = item["reason"]) {
                is JsonString -> if (reason.value !in UNSUPPORTED_REASONS) {
                    val allowed = UNSUPPORTED_REASONS.joinToString()
                    f.add("$at/reason", LintRule.UNSUPPORTED_CAPABILITY, "reason must be one of $allowed.")
                }

                null -> f.add("$at/reason", LintRule.UNSUPPORTED_CAPABILITY, "reason is missing.")
                else -> f.add("$at/reason", LintRule.UNSUPPORTED_CAPABILITY, "reason must be a text.")
            }
            val id = when (val raw = item["id"]) {
                is JsonString -> raw.value
                null -> {
                    f.add("$at/id", LintRule.UNSUPPORTED_CAPABILITY, "id is missing.")
                    return@forEachIndexed
                }

                else -> {
                    f.add("$at/id", LintRule.UNSUPPORTED_CAPABILITY, "id must be a text.")
                    return@forEachIndexed
                }
            }
            if (CapabilityId.parseOrNull(id) == null) {
                f.add(
                    "$at/id",
                    LintRule.UNSUPPORTED_CAPABILITY,
                    "The capability ID \"$id\" is not valid. Use a kind prefix, then dot-separated lower case parts.",
                )
                return@forEachIndexed
            }
            val first = firstIndexOfId.putIfAbsent(id, i)
            if (first != null) {
                f.add("$at/id", LintRule.UNSUPPORTED_CAPABILITY, "Entry $first already lists this capability.")
            }
        }
    }

    /** Reads a required text member of an `nv_allowlist` entry. */
    private fun nvText(f: FileErrors, entry: JsonObject, at: String, key: String): String? =
        when (val value = entry[key]) {
            is JsonString -> if (value.value.isEmpty()) {
                f.add("$at/$key", LintRule.NV_ALLOWLIST_ENTRY, "$key must not be empty.")
                null
            } else {
                value.value
            }

            null -> {
                f.add("$at/$key", LintRule.NV_ALLOWLIST_ENTRY, "The entry has no $key.")
                null
            }

            else -> {
                f.add("$at/$key", LintRule.NV_ALLOWLIST_ENTRY, "$key must be a text.")
                null
            }
        }

    private fun checkQdb(f: FileErrors, root: JsonObject, maps: MapIndex) {
        val qdb = f.obj(root, "", "qdb") ?: return

        val mapId = f.str(qdb, "/qdb", "f3_map")
        val map = mapId?.let { id ->
            val usable = maps.usable[id]
            when {
                usable != null -> usable

                id in maps.allIds -> f.add(
                    "/qdb/f3_map",
                    LintRule.F3_MAP_MISSING,
                    "The F3 map \"$id\" has lint errors. The profile cannot use it.",
                ).let { null }

                else -> f.add("/qdb/f3_map", LintRule.F3_MAP_MISSING, "No F3 map has the id \"$id\".").let { null }
            }
        }

        val list = f.arr(qdb, "/qdb", "qdbs") ?: return
        val firstIndexOfGuid = HashMap<String, Int>()
        val mainEntries = ArrayList<Int>()
        val digestOf = HashMap<Int, String>()

        list.items.forEachIndexed { i, item ->
            val at = "/qdb/qdbs/$i"
            if (item !is JsonObject) {
                f.add(at, LintRule.MISSING_OR_WRONG_TYPE, "A qdbs entry must be an object.")
                return@forEachIndexed
            }
            when (val guid = item["guid"]) {
                is JsonString -> if (!GUID_PATTERN.matches(guid.value)) {
                    f.add(
                        "$at/guid",
                        LintRule.QDB_GUID,
                        "The GUID must be 32 lower case hexadecimal characters with no hyphens.",
                    )
                } else {
                    val first = firstIndexOfGuid.putIfAbsent(guid.value, i)
                    if (first != null) {
                        f.add("$at/guid", LintRule.QDB_GUID, "Entry $first already has this GUID.")
                    }
                }

                null -> f.add("$at/guid", LintRule.QDB_GUID, "The entry has no guid.")

                else -> f.add("$at/guid", LintRule.QDB_GUID, "guid must be a text.")
            }
            val digest = item["sha256"]
            if (digest == null) {
                f.add("$at/sha256", LintRule.SHA256_FORMAT, "The entry has no sha256.")
            } else {
                checkSha256(f, "$at/sha256", digest)?.let { digestOf[i] = it }
            }
            when (val role = item["role"]) {
                is JsonString -> when (role.value) {
                    ROLE_MAIN -> {
                        mainEntries.add(i)
                    }

                    ROLE_MODEM_OEM -> Unit

                    else -> f.add("$at/role", LintRule.QDB_MAIN_ROLE, "role must be $ROLE_MAIN or $ROLE_MODEM_OEM.")
                }

                null -> Unit

                else -> f.add("$at/role", LintRule.QDB_MAIN_ROLE, "role must be a text.")
            }
        }

        when {
            mainEntries.isEmpty() ->
                f.add(
                    "/qdb/qdbs",
                    LintRule.QDB_MAIN_ROLE,
                    "Exactly one entry must have the role main. No entry has it.",
                )

            mainEntries.size > 1 -> mainEntries.drop(1).forEach { i ->
                f.add(
                    "/qdb/qdbs/$i/role",
                    LintRule.QDB_MAIN_ROLE,
                    "Exactly one entry must have the role main. Entry ${mainEntries.first()} has it.",
                )
            }
        }

        val main = mainEntries.singleOrNull() ?: return
        val mainDigest = digestOf[main] ?: return
        if (map != null && mainDigest !in map.digests) {
            f.add(
                "/qdb/qdbs/$main/sha256",
                LintRule.F3_MAP_DIGEST_MISMATCH,
                "The F3 map \"$mapId\" does not list this digest in qdb_match.qdb_sha256.",
            )
        }
    }

    private fun checkMaskSets(f: FileErrors, root: JsonObject) {
        val sets = f.obj(root, "", "mask_sets") ?: return
        MASK_SET_NAMES.forEach { name ->
            val set = f.obj(sets, "/mask_sets", name) ?: return@forEach
            MASK_RANGE_LISTS.forEach { listName ->
                val at = "/mask_sets/$name"
                if (set[listName] == null) return@forEach
                val ranges = f.arr(set, at, listName) ?: return@forEach
                // The last valid range (for the sort check) and the valid range that reaches
                // furthest so far (for the overlap check), so [0,10],[2,3],[5,6] reports range 2.
                var previous: IndexedValue<LongRange>? = null
                var furthest: IndexedValue<Long>? = null
                ranges.items.forEachIndexed { i, item ->
                    val itemAt = "$at/$listName/$i"
                    val range = checkRange(f, itemAt, item) ?: return@forEachIndexed
                    val prev = previous
                    val reach = furthest
                    if (prev != null && range.first < prev.value.first) {
                        val message = "Sort the ranges by first. Range ${prev.index} starts later."
                        f.add(itemAt, LintRule.MASK_RANGE, message)
                    } else if (reach != null && range.first <= reach.value) {
                        f.add(itemAt, LintRule.MASK_RANGE, "This range overlaps range ${reach.index}.")
                    }
                    previous = IndexedValue(i, range)
                    if (reach == null || range.last > reach.value) furthest = IndexedValue(i, range.last)
                }
            }
        }
    }

    /** Checks one range. Returns it when both bounds are valid and first is not after last. */
    private fun checkRange(f: FileErrors, at: String, item: JsonValue): LongRange? {
        if (item !is JsonObject) {
            f.add(at, LintRule.MISSING_OR_WRONG_TYPE, "A range must be an object.")
            return null
        }
        val first = f.int(item, at, "first")
        val last = f.int(item, at, "last")
        listOf("first" to first, "last" to last).forEach { (key, value) ->
            if (value != null && value !in 0..MAX_U16) {
                f.add("$at/$key", LintRule.MASK_RANGE, "$key must be from 0 to $MAX_U16.")
            }
        }
        if (first == null || last == null || first !in 0..MAX_U16 || last !in 0..MAX_U16) return null
        if (first > last) {
            f.add(at, LintRule.MASK_RANGE, "first ($first) must not be after last ($last).")
            return null
        }
        return first..last
    }

    private fun readMatch(f: FileErrors, root: JsonObject): MatchInfo? {
        val match = f.obj(root, "", "match") ?: return null
        val manufacturer = f.str(match, "/match", "manufacturer")
        val models = f.strList(match, "/match", "model")
        val prefixes = f.strList(match, "/match", "fingerprint_prefix")
        if (models != null && models.isEmpty()) {
            f.add("/match/model", LintRule.MISSING_OR_WRONG_TYPE, "The list needs at least one model.")
        }
        if (manufacturer == null || models.isNullOrEmpty() || prefixes == null) return null
        return MatchInfo(manufacturer, models, prefixes)
    }

    /**
     * Two profiles overlap when one phone can match both with equal priority. Matching uses an exact
     * model match and then the longest matching fingerprint prefix. A profile with an empty prefix
     * list matches every fingerprint with priority zero. A profile with prefixes matches only when a
     * prefix matches. So a tie needs the same manufacturer, a shared model, and either a shared
     * prefix or two empty prefix lists. The comparison ignores case, so that it finds every tie that
     * a case-insensitive matcher could see.
     */
    private fun checkOverlappingMatches(profiles: List<ProfileInfo>, errors: MutableList<LintError>) {
        val withMatch = profiles.filter { it.match != null }
        for (a in withMatch.indices) {
            for (b in a + 1 until withMatch.size) {
                val pa = withMatch[a]
                val pb = withMatch[b]
                val reason = overlap(pa.match!!, pb.match!!) ?: continue
                errors += overlapError(pa.file, pb.file, reason)
                errors += overlapError(pb.file, pa.file, reason)
            }
        }
    }

    private fun overlapError(file: String, other: String, reason: String): LintError =
        LintError(file, "/match", LintRule.OVERLAPPING_MATCH, "The match block overlaps $other: $reason.")

    private fun overlap(a: MatchInfo, b: MatchInfo): String? {
        if (!a.manufacturer.equals(b.manufacturer, ignoreCase = true)) return null
        val modelsB = b.models.mapTo(HashSet()) { it.lowercase() }
        val model = a.models.firstOrNull { it.lowercase() in modelsB } ?: return null
        if (a.prefixes.isEmpty() && b.prefixes.isEmpty()) {
            return "both select model \"$model\" with no fingerprint prefix"
        }
        val prefixesB = b.prefixes.mapTo(HashSet()) { it.lowercase() }
        val prefix = a.prefixes.firstOrNull { it.lowercase() in prefixesB } ?: return null
        return "both select model \"$model\" with fingerprint prefix \"$prefix\""
    }

    // ---------------------------------------------------------------------------------------------
    // Shared helpers

    /** Checks one digest. Returns it when it is 64 lower case hexadecimal characters. */
    private fun checkSha256(f: FileErrors, at: String, value: JsonValue): String? {
        if (value !is JsonString || !SHA256_PATTERN.matches(value.value)) {
            f.add(at, LintRule.SHA256_FORMAT, "A SHA-256 digest must be 64 lower case hexadecimal characters.")
            return null
        }
        return value.value
    }

    /** Collects the errors of one file and reads typed members, with an error when they are absent or wrong. */
    private class FileErrors(val file: String, private val errors: MutableList<LintError>) {
        fun add(pointer: String, rule: LintRule, message: String) {
            errors += LintError(file, pointer, rule, message)
        }

        fun obj(
            parent: JsonObject,
            at: String,
            key: String,
            rule: LintRule = LintRule.MISSING_OR_WRONG_TYPE,
        ): JsonObject? = when (val value = parent[key]) {
            is JsonObject -> value
            null -> missing(at, key, rule)
            else -> wrongType(at, key, "an object", rule)
        }

        fun arr(parent: JsonObject, at: String, key: String): JsonArray? = when (val value = parent[key]) {
            is JsonArray -> value
            null -> missing(at, key)
            else -> wrongType(at, key, "a list")
        }

        fun str(
            parent: JsonObject,
            at: String,
            key: String,
            rule: LintRule = LintRule.MISSING_OR_WRONG_TYPE,
        ): String? = when (val value = parent[key]) {
            is JsonString -> value.value.ifEmpty { wrongType(at, key, "a text that is not empty", rule) }
            null -> missing(at, key, rule)
            else -> wrongType(at, key, "a text", rule)
        }

        fun int(parent: JsonObject, at: String, key: String, rule: LintRule = LintRule.MISSING_OR_WRONG_TYPE): Long? =
            when (val value = parent[key]) {
                is JsonNumber -> value.asLong ?: wrongType(at, key, "a whole number", rule)
                null -> missing(at, key, rule)
                else -> wrongType(at, key, "a whole number", rule)
            }

        /** A list of texts that are not empty. Returns null and reports when any item is wrong. */
        fun strList(parent: JsonObject, at: String, key: String): List<String>? {
            val list = arr(parent, at, key) ?: return null
            var ok = true
            val out = list.items.mapIndexedNotNull { i, item ->
                if (item is JsonString && item.value.isNotEmpty()) {
                    item.value
                } else {
                    add(
                        JsonPointer.child(JsonPointer.child(at, key), i),
                        LintRule.MISSING_OR_WRONG_TYPE,
                        "The item must be a text that is not empty.",
                    )
                    ok = false
                    null
                }
            }
            return if (ok) out else null
        }

        private fun missing(at: String, key: String, rule: LintRule = LintRule.MISSING_OR_WRONG_TYPE): Nothing? {
            add(JsonPointer.child(at, key), rule, "$key is missing.")
            return null
        }

        private fun wrongType(
            at: String,
            key: String,
            what: String,
            rule: LintRule = LintRule.MISSING_OR_WRONG_TYPE,
        ): Nothing? {
            add(JsonPointer.child(at, key), rule, "$key must be $what.")
            return null
        }
    }

    public companion object {
        private const val JSON_SUFFIX = ".json"
        private const val ROLE_MAIN = "main"
        private const val ROLE_MODEM_OEM = "modem_oem"
        private const val MAX_U16 = 65_535L

        private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        private const val ID_FORMAT = "Use 1 to 64 lower case letters, digits, dots, hyphens or underscores."
        private val TOKEN_PATTERN = Regex("^[a-z][a-z0-9_]{0,63}$")
        private const val TOKEN_FORMAT = "Use a lower case letter, then lower case letters, digits or underscores."
        private const val SCHEMA_VERSION = 1L
        private const val MAX_VERSION = 1_000_000L
        private const val MAX_ARG_INDEX = 31L
        private const val MAX_WITHIN_MS = 60_000L
        private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
        private val GUID_PATTERN = Regex("^[0-9a-f]{32}$")
        private val RAW_VALUE_PATTERN = Regex("^-?[0-9]{1,10}$")
        private val VERIFIED_VALUES = listOf("proven", "pending")
        private const val UNSPECIFIED_SUFFIX = "_UNSPECIFIED"
        private val NV_PATH_PATTERN = Regex("^(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+$")

        private val UNSUPPORTED_REASONS = listOf("modem_unsupported", "oem_absent", "no_diag", "android_too_old")
        private val APPLIES_VALUES = listOf("live", "on_modem_restart", "unknown")
        private val REVERT_VALUES = listOf("restore_prev", "unlink_if_absent")
        private val MASK_SET_NAMES = listOf("minimal", "standard", "research")
        private val MASK_RANGE_LISTS = listOf("log_codes", "ssid_ranges")
    }
}
