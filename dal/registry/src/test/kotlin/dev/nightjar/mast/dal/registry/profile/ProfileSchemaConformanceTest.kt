package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue
import org.junit.Test

/**
 * Checks the typed model against `schema/device-profile.schema.json`: every object's allowed and
 * required keys, every enum, and the schema version. A schema change without a parser change
 * fails here.
 */
class ProfileSchemaConformanceTest {

    private val schema = ProfileFixtures.schema()

    private fun JsonValue.at(vararg path: String): JsonValue = path.fold(this) { node, key ->
        when (node) {
            is JsonObject -> node.members[key] ?: error("Schema has no key $key")
            is JsonArray -> node.items[key.toInt()]
            else -> error("Schema node at $key is not a container")
        }
    }

    private fun keysOf(node: JsonValue): ObjectKeys {
        val properties = (node.at("properties") as JsonObject).members.keys
        val required = ((node as JsonObject).members["required"] as? JsonArray)?.items.orEmpty()
            .map { (it as JsonString).value }
            .toSet()
        return ObjectKeys(properties, required)
    }

    private fun enumOf(vararg path: String): List<String> =
        (schema.at(*path, "enum") as JsonArray).items.map { (it as JsonString).value }

    @Test
    fun everyObjectHasTheSchemaKeys() {
        val expected = listOf(
            ProfileKeys.TOP to schema,
            ProfileKeys.MATCH to schema.at("properties", "match"),
            ProfileKeys.TRANSPORTS to schema.at("properties", "transports"),
            ProfileKeys.DIAG_CMD to schema.at("properties", "transports", "properties", "diag_cmd"),
            ProfileKeys.MODEM_CLIENT to
                schema.at("properties", "transports", "properties", "known_modem_clients", "items"),
            ProfileKeys.DCI to schema.at("properties", "transports", "properties", "dci"),
            ProfileKeys.UNSUPPORTED_CAPABILITY to schema.at("properties", "unsupported_capabilities", "items"),
            ProfileKeys.OTA_RATS to schema.at("properties", "ota_rats"),
            ProfileKeys.QDB to schema.at("properties", "qdb"),
            ProfileKeys.QDB_ENTRY to schema.at("properties", "qdb", "properties", "qdbs", "items"),
            ProfileKeys.MASK_SETS to schema.at("properties", "mask_sets"),
            ProfileKeys.MASK_SET to schema.at("\$defs", "maskSet"),
            ProfileKeys.SSID_RANGE to schema.at("\$defs", "maskSet", "properties", "ssid_ranges", "items"),
            ProfileKeys.SSID to schema.at("\$defs", "maskSet", "properties", "ssids", "items"),
            ProfileKeys.LOG_CODE to schema.at("\$defs", "maskSet", "properties", "log_codes", "items"),
            ProfileKeys.NV_ITEM to schema.at("properties", "nv_allowlist", "items"),
            ProfileKeys.GPS_CONF to schema.at("properties", "gps_conf", "items", "anyOf", "1"),
        )
        expected.forEach { (parserKeys, schemaNode) ->
            // An ignored key is not part of the schema: the parser accepts it and no build reads it.
            assertThat(parserKeys.copy(ignored = emptySet())).isEqualTo(keysOf(schemaNode))
            assertThat(keysOf(schemaNode).allowed).containsNoneIn(parserKeys.ignored)
        }
    }

    @Test
    fun everyEnumHasTheSchemaValues() {
        assertThat(OtaLogs.entries.map { it.jsonName }).containsExactlyElementsIn(enumOf("properties", "ota_logs"))
        OtaRat.entries.forEach { rat ->
            assertThat(OtaLogs.entries.map { it.jsonName })
                .containsExactlyElementsIn(enumOf("properties", "ota_rats", "properties", rat.jsonName))
        }
        assertThat(OtaRat.entries.map { it.jsonName })
            .containsExactlyElementsIn((schema.at("properties", "ota_rats", "properties") as JsonObject).members.keys)
        assertThat(QdbSource.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "qdb", "properties", "source"))
        assertThat(QdbRole.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "qdb", "properties", "qdbs", "items", "properties", "role"))
        assertThat(ProfileRequest.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "unsupported_requests", "items"))
        assertThat(UnsupportedReason.entries.map { it.jsonName }).containsExactlyElementsIn(
            enumOf("properties", "unsupported_capabilities", "items", "properties", "reason"),
        )
        assertThat(NvApplies.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "nv_allowlist", "items", "properties", "applies"))
        assertThat(NvRevert.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "nv_allowlist", "items", "properties", "revert"))
        assertThat(GpsConfRole.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "gps_conf", "items", "anyOf", "1", "properties", "role"))
        assertThat(GpsConfApplies.entries.map { it.jsonName })
            .containsExactlyElementsIn(enumOf("properties", "gps_conf", "items", "anyOf", "1", "properties", "applies"))
    }

    @Test
    fun theSchemaVersionMatches() {
        val const = schema.at("properties", "schemaVersion", "const") as JsonNumber
        assertThat(const.asLong).isEqualTo(DeviceProfileParser.SCHEMA_VERSION.toLong())
    }

    @Test
    fun theSchemaIsStrictAtEveryObject() {
        listOf(
            schema,
            schema.at("properties", "match"),
            schema.at("properties", "transports"),
            schema.at("properties", "qdb"),
            schema.at("properties", "ota_rats"),
            schema.at("properties", "mask_sets"),
            schema.at("properties", "nv_allowlist", "items"),
            schema.at("\$defs", "maskSet"),
        ).forEach { node ->
            assertThat(node.at("additionalProperties")).isEqualTo(JsonBoolean(false))
        }
    }
}
