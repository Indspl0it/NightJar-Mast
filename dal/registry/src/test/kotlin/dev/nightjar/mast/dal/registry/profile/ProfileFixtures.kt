package dev.nightjar.mast.dal.registry.profile

import dev.nightjar.mast.dal.registry.lint.EventContract
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import java.io.File
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** Profile JSON, signing keys and in-memory sources for the profile tests. Synthetic data only. */
internal object ProfileFixtures {

    const val DEFAULT_NV: String = """[
      {
        "path": "/nv/item_files/test/feature_flag",
        "encoding": "u8_bool",
        "max_bytes": 1,
        "applies": "on_modem_restart",
        "revert": "restore_prev"
      }
    ]"""

    /** The F3 map id that every fixture profile names. */
    const val MAP_ID: String = "test-modem-1.0"

    /** The main database digest of every fixture profile. The fixture map lists it. */
    const val MAIN_SHA256: String = "0000000000000000000000000000000000000000000000000000000000000001"

    /** The enum value names of the `state` field in the test event contract. */
    val STATE_VALUES: Set<String> = setOf("STATE_UNSPECIFIED", "STATE_REGISTERED_HOME")

    /** An F3 map id that no map has: the linter refuses a profile that names it. */
    const val MISSING_F3_MAP: String = "no-such-map"

    /** A valid F3 map that matches [MAIN_SHA256] and passes the linter with [TestLinting]. */
    fun mapJson(id: String = MAP_ID): String = """
        {
          "schemaVersion": 1,
          "map": "$id",
          "version": 1,
          "qdb_match": { "build_prefix": "TEST.MODEM.1.0", "qdb_sha256": ["$MAIN_SHA256"] },
          "rules": [
            {
              "id": "reg_accept",
              "file": "test_reg.c",
              "pattern": "Registration Accept",
              "emit": { "type": "RegistrationState", "fields": { "state": "STATE_REGISTERED_HOME" } },
              "verified": "proven"
            }
          ]
        }
    """.trimIndent()

    /** A valid profile. Each parameter replaces one part. [extra] adds raw top-level members. */
    fun profileJson(
        id: String = "test-phone",
        version: Int = 1,
        manufacturer: String = "TestMaker",
        models: List<String> = listOf("TM-1"),
        prefixes: List<String> = listOf("TestMaker/tm1/"),
        nvAllowList: String = DEFAULT_NV,
        f3Map: String = MAP_ID,
        backupPartitions: String = "[\"modemst1\"]",
        extra: String = "",
    ): String = """
        {
          "schemaVersion": 1,
          "profile": "$id",
          "version": $version,
          "match": {
            "manufacturer": "$manufacturer",
            "model": ${models.toJsonList()},
            "fingerprint_prefix": ${prefixes.toJsonList()}
          },
          "chipset": "qualcomm",
          "backend": "qualcomm",
          "transports": { "diag": "qrtr" },
          "qrtr_services": { "nas": 3 },
          "qdb": {
            "source": "modem_partition",
            "path": "image/test/qdsp6m.qdb",
            "f3_map": "$f3Map",
            "qdbs": [
              {
                "guid": "00000000000040008000000000000001",
                "sha256": "0000000000000000000000000000000000000000000000000000000000000001",
                "role": "main"
              }
            ]
          },
          "ota_logs": "unknown",
          "mask_sets": {
            "minimal": { "ssids": [{ "ssid": 3000 }] },
            "standard": { "ssids": [{ "ssid": 3000 }] },
            "research": { "ssid_ranges": [{ "first": 3000, "last": 3013 }] }
          },
          "nv_allowlist": $nvAllowList,
          "backup_partitions": $backupPartitions,
          "gps_conf": [],
          "oem": {},
          "quirks"${if (extra.isEmpty()) ": []" else ": [],\n          $extra"}
        }
    """.trimIndent()

    fun profileBytes(id: String = "test-phone"): ByteArray = profileJson(id = id).toByteArray(Charsets.UTF_8)

    /** A profile that an import may carry: no allow-list entries and no backup partitions. */
    fun importJson(
        id: String = "my-import",
        models: List<String> = listOf("TM-1"),
        prefixes: List<String> = listOf("TestMaker/tm1/"),
        f3Map: String = MAP_ID,
    ): String = profileJson(
        id = id,
        models = models,
        prefixes = prefixes,
        nvAllowList = "[]",
        backupPartitions = "[]",
        f3Map = f3Map,
    )

    private fun List<String>.toJsonList(): String = joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

    /** The schema file of the profiles module, found from the test working folder upwards. */
    fun schemaFile(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "profiles/src/main/assets/schema/device-profile.schema.json")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("device-profile.schema.json not found above ${File("").absolutePath}")
    }

    /** The parsed schema document. */
    fun schema(): JsonObject = JsonParser().parse(schemaFile().readBytes()) as JsonObject
}

/** An Ed25519 key pair made for one test, and the public key file text the loader reads. */
internal class TestSigner {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** Base64 SubjectPublicKeyInfo, as the build writes it. */
    val publicKeyText: String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    val verifier: DataSignatureVerifier = checkNotNull(Ed25519DataVerifier.fromPublicKeyText(publicKeyText))

    fun sign(data: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(keyPair.private)
        update(data)
        sign()
    }
}

/** An in-memory [ProfileAssetSource]. */
internal class FakeAssetSource : ProfileAssetSource {
    val files: MutableMap<String, ByteArray> = LinkedHashMap()
    val failing: MutableSet<String> = HashSet()
    val throwing: MutableSet<String> = HashSet()
    val reads: MutableList<String> = ArrayList()

    /** When set, [list] returns these names for `devices` instead of the names in [files]. */
    var devicesListing: List<String>? = null

    /** Adds the fixture F3 map `f3maps/test-modem-1.0.json` (or [bytes]) and, when [signer] is set, its signature. */
    fun addMap(signer: TestSigner?, bytes: ByteArray = ProfileFixtures.mapJson().toByteArray()) {
        val name = "f3maps/${ProfileFixtures.MAP_ID}.json"
        files[name] = bytes
        if (signer != null) files["$name.sig"] = signer.sign(bytes)
    }

    /** Adds `devices/<name>` and, when [signer] is set, its signature file. */
    fun addProfile(name: String, bytes: ByteArray, signer: TestSigner?) {
        files["devices/$name"] = bytes
        if (signer != null) files["devices/$name.sig"] = signer.sign(bytes)
    }

    override fun list(dir: String): List<String> = devicesListing?.takeIf { dir == "devices" } ?: files.keys
        .filter { it.startsWith("$dir/") }
        .map { it.removePrefix("$dir/") }
        .filter { '/' !in it }

    override fun read(path: String, maxBytes: Int): AssetRead {
        reads += path
        if (path in throwing) throw IllegalStateException("test failure")
        if (path in failing) return AssetRead.Failed("IOException")
        val bytes = files[path] ?: return AssetRead.Absent
        return if (bytes.size > maxBytes) AssetRead.TooLarge else AssetRead.Bytes(bytes.copyOf())
    }
}

/**
 * The real linter with a small event contract, so the tests do not depend on the full event
 * proto. [contractCalls] counts the contract look-ups: it stays 0 while the linter never ran on an
 * F3 map. With [crash] set, the contract throws, which makes the linter stop with an error.
 */
internal class TestLinting(private val crash: Boolean = false) {
    var contractCalls: Int = 0
        private set

    private val contract = object : EventContract {
        override fun fieldsOf(bodyType: String): Set<String>? {
            contractCalls++
            check(!crash) { "contract failure" }
            return if (bodyType == "RegistrationState") setOf("state") else null
        }

        override fun enumValuesOf(bodyType: String, field: String): Set<String>? {
            contractCalls++
            check(!crash) { "contract failure" }
            return if (bodyType == "RegistrationState" && field == "state") ProfileFixtures.STATE_VALUES else null
        }
    }

    val linter: ProfileLinter = ProfileLinter(contract)
}

/** An in-memory [ProfileOverrideStore]. */
internal class FakeOverrideStore : ProfileOverrideStore {
    var saved: ProfileOverride? = null
    var failLoad: Boolean = false
    var failSave: Boolean = false
    var failClear: Boolean = false

    override fun load(): ProfileOverride? {
        if (failLoad) throw IOException("store damaged")
        return saved
    }

    override fun save(override: ProfileOverride) {
        if (failSave) throw IOException("disk full")
        saved = override
    }

    override fun clear() {
        if (failClear) throw IOException("disk full")
        saved = null
    }
}
