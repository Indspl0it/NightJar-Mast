package dev.nightjar.mast.dal.registry.lint

/**
 * Synthetic profile and F3-map fixtures for the linter tests. Every value is invented: the
 * manufacturer is ExampleCo, digests and GUIDs are counters.
 *
 * Each builder returns fresh mutable maps and lists, so a test can change one member and write the
 * result back to JSON with [toJson].
 */
internal object LintFixtures {
    const val MAIN_SHA256 = "0000000000000000000000000000000000000000000000000000000000000001"
    const val OEM_SHA256 = "0000000000000000000000000000000000000000000000000000000000000002"
    const val MAIN_GUID = "00000000000040008000000000000001"
    const val OEM_GUID = "00000000000040008000000000000002"
    const val MAP_ID = "example-modem-1.0"

    /** A small event contract with two body types, so tests do not depend on the full proto. */
    val contract: EventContract = EventContract.of(
        bodies = mapOf(
            "RegistrationState" to setOf("state", "net_type", "plmn_mcc", "plmn_mnc"),
            "ModemCrash" to setOf("reason"),
        ),
        enums = mapOf(
            "RegistrationState.state" to setOf("STATE_UNSPECIFIED", "STATE_REGISTERED_HOME", "STATE_SEARCHING"),
            "RegistrationState.net_type" to setOf("NET_TYPE_UNSPECIFIED", "NET_TYPE_LTE", "NET_TYPE_NR_SA"),
        ),
    )

    fun profile(id: String = "example-phone", model: String = "EX-1000"): MutableMap<String, Any?> = linkedMapOf(
        "schemaVersion" to 1,
        "profile" to id,
        "version" to 1,
        "match" to linkedMapOf(
            "manufacturer" to "ExampleCo",
            "model" to mutableListOf(model),
            "fingerprint_prefix" to mutableListOf("ExampleCo/$model/"),
        ),
        "chipset" to "qualcomm",
        "backend" to "qualcomm",
        "transports" to linkedMapOf("diag" to "qrtr"),
        "qrtr_services" to linkedMapOf("nas" to 3),
        "qdb" to linkedMapOf(
            "source" to "modem_partition",
            "path" to "image/example/qdsp6m.qdb",
            "f3_map" to MAP_ID,
            "qdbs" to mutableListOf(
                linkedMapOf("guid" to MAIN_GUID, "sha256" to MAIN_SHA256, "role" to "main"),
                linkedMapOf("guid" to OEM_GUID, "sha256" to OEM_SHA256, "role" to "modem_oem"),
            ),
        ),
        "ota_logs" to "unknown",
        "mask_sets" to linkedMapOf(
            "minimal" to linkedMapOf("ssids" to mutableListOf(linkedMapOf("ssid" to 3000))),
            "standard" to linkedMapOf(
                "ssids" to mutableListOf(linkedMapOf("ssid" to 3000)),
                "log_codes" to mutableListOf(linkedMapOf("first" to 45056, "last" to 45311)),
            ),
            "research" to linkedMapOf(
                "ssid_ranges" to mutableListOf(linkedMapOf("first" to 3000, "last" to 3013)),
            ),
        ),
        "nv_allowlist" to mutableListOf(
            linkedMapOf(
                "path" to "/nv/item_files/example/feature_flag",
                "encoding" to "u8_bool",
                "max_bytes" to 1,
                "applies" to "on_modem_restart",
                "revert" to "restore_prev",
            ),
        ),
        "backup_partitions" to mutableListOf("modemst1", "modemst2"),
        "gps_conf" to mutableListOf<Any?>(),
        "oem" to linkedMapOf<String, Any?>(),
        "quirks" to mutableListOf<Any?>(),
    )

    fun map(id: String = MAP_ID): MutableMap<String, Any?> = linkedMapOf(
        "schemaVersion" to 1,
        "map" to id,
        "version" to 1,
        "qdb_match" to linkedMapOf(
            "build_prefix" to "EXAMPLE.MODEM.1.0",
            "qdb_sha256" to mutableListOf(MAIN_SHA256),
        ),
        "rules" to mutableListOf(
            linkedMapOf(
                "id" to "reg_accept",
                "file" to "example_reg.c",
                "pattern" to "Registration Accept",
                "emit" to linkedMapOf(
                    "type" to "RegistrationState",
                    "fields" to linkedMapOf("state" to "STATE_REGISTERED_HOME", "net_type" to "NET_TYPE_NR_SA"),
                ),
                "verified" to "proven",
            ),
            linkedMapOf(
                "id" to "reg_cause",
                "file" to "example_reg.c",
                "pattern" to "Accept mcc=%d",
                "args" to linkedMapOf("mcc" to 0),
                "enrich" to linkedMapOf(
                    "of" to "reg_accept",
                    "within_ms" to 100,
                    "fields" to linkedMapOf("plmn_mcc" to linkedMapOf("arg" to "mcc")),
                ),
                "verified" to "pending",
            ),
        ),
    )

    fun profileSource(profile: Map<String, Any?>, name: String = "devices/${profile["profile"]}.json"): LintSource =
        LintSource(name, toJson(profile))

    fun mapSource(map: Map<String, Any?>, name: String = "f3maps/${map["map"]}.json"): LintSource =
        LintSource(name, toJson(map))

    /** Lints one profile with the default map, or the given maps. */
    fun lint(profiles: List<Map<String, Any?>>, maps: List<Map<String, Any?>> = listOf(map())): LintReport =
        ProfileLinter(contract).lint(profiles.map { profileSource(it) }, maps.map { mapSource(it) })

    @Suppress("UNCHECKED_CAST")
    fun MutableMap<String, Any?>.obj(key: String): MutableMap<String, Any?> = this[key] as MutableMap<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun MutableMap<String, Any?>.list(key: String): MutableList<Any?> = this[key] as MutableList<Any?>

    @Suppress("UNCHECKED_CAST")
    fun MutableList<Any?>.objAt(index: Int): MutableMap<String, Any?> = this[index] as MutableMap<String, Any?>

    /** Writes Kotlin maps, lists, strings, numbers, booleans, null and [JsonValue] trees as JSON text. */
    fun toJson(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null, JsonNull -> out.append("null")

            is String -> writeString(out, value)

            is Boolean, is Int, is Long, is Double -> out.append(value.toString())

            is JsonString -> writeString(out, value.value)

            is JsonNumber -> out.append(value.text)

            is JsonBoolean -> out.append(value.value.toString())

            is JsonArray -> write(out, value.items)

            is JsonObject -> write(out, value.members)

            is Map<*, *> -> {
                out.append('{')
                value.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(',')
                    writeString(out, k as String)
                    out.append(':')
                    write(out, v)
                }
                out.append('}')
            }

            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    write(out, v)
                }
                out.append(']')
            }

            else -> error("Unsupported fixture value: $value")
        }
    }

    private fun writeString(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c < ' ' -> out.append(String.format("\\u%04x", c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }
}
