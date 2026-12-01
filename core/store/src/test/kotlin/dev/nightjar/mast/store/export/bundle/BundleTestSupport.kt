package dev.nightjar.mast.store.export.bundle

import dev.nightjar.mast.store.export.chain.BundleRawFiles
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonParser
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.RecordType
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.ZipInputStream

/** A software EC P-256 signer with the same output as the Keystore signer. */
internal class SoftwareSigner(private val failing: Boolean = false) : ExportSigner {
    val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    override fun publicKeySpki(): ByteArray {
        if (failing) throw ExportSigningException("test key failure")
        return keyPair.public.encoded
    }

    override fun sign(message: ByteArray): ByteArray {
        if (failing) throw ExportSigningException("test key failure")
        return ExportKeyRules.sign(keyPair.private, message)
    }
}

/** The synthetic values of the bundle tests. */
internal object BundleFixtures {
    /** The synthetic subscriber identity of the test PLMN 001-01. */
    const val OWN_IMSI: String = "001010000000001"

    val DEVICE = ExportDeviceInfo(
        appVersion = "1.0.0-test",
        deviceModel = "TestPhone",
        buildFingerprint = "test/test/test:16/TEST/1:user/release-keys",
        modemBuild = null,
        tier = "T5",
        profileId = "test-phone",
        profileVersion = 3L,
    )

    fun obj(vararg fields: Pair<String, JsonValue>) = JsonObject(linkedMapOf(*fields))

    fun incident(id: Long, ts: Long, detail: String = "plain detail") = CollectedRecord(
        RecordType.INCIDENT,
        ts,
        obj(
            "id" to JsonInt(id),
            "kind" to JsonString("network_downgrade"),
            "verdict" to JsonString("watch"),
            "opened_ms" to JsonInt(ts),
            "last_ms" to JsonInt(ts),
            "gates" to JsonArray(listOf(obj("gate_id" to JsonString("attach_window"), "detail" to JsonString(detail)))),
        ),
    )

    fun finding(id: Long, incidentId: Long, ts: Long, analyzer: String = "network_downgrade", version: Long = 2) = CollectedRecord(
        RecordType.FINDING,
        ts,
        obj(
            "id" to JsonInt(id),
            "incident_id" to JsonInt(incidentId),
            "analyzer_id" to JsonString(analyzer),
            "analyzer_version" to JsonInt(version),
            "strength" to JsonString("MEDIUM"),
            "reason_key" to JsonString("downgrade_to_2g"),
            "ts_ms" to JsonInt(ts),
        ),
    )
}

/** The entries of a zip, by name, in the order they appear. */
internal fun unzip(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
    val out = LinkedHashMap<String, ByteArray>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            out[entry.name] = zip.readBytes()
        }
    }
    return out
}

/** The raw files of an unzipped bundle, for the chain verifier. */
internal class ZipRawFiles(private val entries: Map<String, ByteArray>) : BundleRawFiles {
    override val paths: Set<String> = entries.keys.filter { it.startsWith("raw/") }.toSet()

    override fun read(path: String): ByteArray? = entries[path]
}

/** The parsed manifest of an unzipped bundle. */
internal fun manifestOf(entries: Map<String, ByteArray>): JsonObject =
    JsonParser.parse(entries.getValue("manifest.json").toString(Charsets.UTF_8)) as JsonObject

/** The lines of `records.jsonl`. */
internal fun recordLines(entries: Map<String, ByteArray>): List<String> =
    entries.getValue("records.jsonl").toString(Charsets.UTF_8).split('\n').filter { it.isNotEmpty() }

/** True when the manifest signature verifies with the public key in the manifest. */
internal fun signatureValid(manifest: JsonObject): Boolean {
    val key = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64.getDecoder().decode((manifest.fields.getValue("public_key") as JsonString).value)),
    )
    val signature = Base64.getDecoder().decode((manifest.fields.getValue("signature") as JsonString).value)
    val unsigned = JsonObject(manifest.fields - "signature")
    return Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(BundleManifest.signedBytes(unsigned))
        verify(signature)
    }
}
