package dev.nightjar.mast.store.export.bundle

import dev.nightjar.mast.store.export.chain.EXPORT_FORMAT
import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.redact.RedactionProfile
import java.util.Base64

/** One analyzer that produced a finding in the bundle. */
data class AnalyzerVersion(val id: String, val version: Long)

/**
 * The facts of one bundle that go into `manifest.json`.
 *
 * @property nonce the chain nonce. Record 0 links to SHA-256 of the format label and this text.
 * @property createdMs when the bundle was made, UTC epoch milliseconds.
 * @property fromMs the start of a range selection, or null for an incident selection.
 * @property toMs the end of a range selection, or null.
 * @property incidentIds the incidents in the bundle, ascending.
 * @property analyzers the analyzers of the findings in the bundle, by id and version.
 * @property recordCount the number of records in `records.jsonl`.
 * @property chainHead the hash of the last record, or the first `prev` for no records.
 * @property recordsDropped the records that the redaction left out.
 * @property ownIdentifiersUnknown true when the default redaction ran without the own identifiers.
 * @property includesRaw true when the bundle has files under `raw/`.
 * @property includesLocation true when the user chose to include the location (position fixes and
 *   places). With false the bundle holds no location.
 */
data class ManifestFacts(
    val nonce: String,
    val createdMs: Long,
    val device: ExportDeviceInfo,
    val fromMs: Long?,
    val toMs: Long?,
    val incidentIds: List<Long>,
    val analyzers: List<AnalyzerVersion>,
    val redaction: RedactionProfile,
    val recordCount: Long,
    val chainHead: String,
    val recordsDropped: Long,
    val ownIdentifiersUnknown: Boolean,
    val includesRaw: Boolean,
    val includesLocation: Boolean,
)

/**
 * Writes `manifest.json`: the facts, the public key of the export key and an ECDSA-SHA256 signature
 * over the canonical (RFC 8785) manifest without the `signature` field. The verification script
 * checks the signature over the same bytes.
 */
object BundleManifest {
    const val FIELD_SIGNATURE: String = "signature"
    const val FIELD_PUBLIC_KEY: String = "public_key"

    /** The manifest without its signature. */
    fun unsigned(facts: ManifestFacts, publicKeySpki: ByteArray): JsonObject {
        val device = facts.device
        val range: JsonValue = if (facts.fromMs != null && facts.toMs != null) {
            JsonObject(mapOf("from_ms" to JsonInt(facts.fromMs), "to_ms" to JsonInt(facts.toMs)))
        } else {
            JsonNull
        }
        val fields = linkedMapOf<String, JsonValue>(
            "format" to JsonString(EXPORT_FORMAT),
            "nonce" to JsonString(facts.nonce),
            "created_ms" to JsonInt(facts.createdMs),
            "app_version" to JsonString(device.appVersion),
            "analyzers" to JsonArray(
                facts.analyzers.map { JsonObject(mapOf("id" to JsonString(it.id), "version" to JsonInt(it.version))) },
            ),
            "device_model" to text(device.deviceModel),
            "build_fingerprint" to text(device.buildFingerprint),
            "modem_build" to text(device.modemBuild),
            "tier" to text(device.tier),
            "profile_id" to text(device.profileId),
            "profile_version" to (device.profileVersion?.let { JsonInt(it) } ?: JsonNull),
            "range" to range,
            "incident_ids" to JsonArray(facts.incidentIds.map { JsonInt(it) }),
            "redaction" to JsonString(facts.redaction.manifestValue),
            "own_identifiers_unknown" to JsonBool(facts.ownIdentifiersUnknown),
            "includes_raw" to JsonBool(facts.includesRaw),
            "includes_location" to JsonBool(facts.includesLocation),
            "record_count" to JsonInt(facts.recordCount),
            "records_dropped" to JsonInt(facts.recordsDropped),
            "chain_head" to JsonString(facts.chainHead),
            FIELD_PUBLIC_KEY to JsonString(base64(publicKeySpki)),
        )
        return JsonObject(fields)
    }

    /** The bytes that the signature covers: the canonical text of [unsigned] in UTF-8. */
    fun signedBytes(unsigned: JsonObject): ByteArray {
        require(FIELD_SIGNATURE !in unsigned.fields) { "The signed part must not hold the signature" }
        return Jcs.serializeToBytes(unsigned)
    }

    /** The full manifest: [facts], the public key and the signature of [signer]. */
    @Throws(ExportSigningException::class)
    fun signed(facts: ManifestFacts, signer: ExportSigner): JsonObject {
        val unsigned = unsigned(facts, signer.publicKeySpki())
        val signature = signer.sign(signedBytes(unsigned))
        return JsonObject(unsigned.fields + (FIELD_SIGNATURE to JsonString(base64(signature))))
    }

    /** Standard base64 with padding, the only form that the verification script accepts. */
    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun text(value: String?): JsonValue = value?.let { JsonString(it) } ?: JsonNull
}
