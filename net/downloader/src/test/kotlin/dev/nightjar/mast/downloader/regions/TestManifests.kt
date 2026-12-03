package dev.nightjar.mast.downloader.regions

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature

/** One region of a test manifest: the box, the build and the content of its file. */
internal class TestRegion(
    val id: String,
    val box: List<Double>,
    val content: ByteArray,
    val build: String = "20261201",
    val name: String = id.uppercase(),
    val country: String = "XX",
) {
    val sha256: String = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    val bytes: Long = content.size.toLong()
}

/** Builds manifests that the test key signs. The Python host tool has its own fixture test. */
internal object TestManifests {
    val keyPair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val otherKeyPair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    fun sign(bytes: ByteArray, key: PrivateKey = keyPair.private): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(key)
            update(bytes)
            sign()
        }

    fun ring(box: List<Double>): String {
        val (w, s, e, n) = box
        return "[[$w,$s],[$e,$s],[$e,$n],[$w,$n],[$w,$s]]"
    }

    /** The JSON of one region entry. A test changes one field through [override]. */
    fun regionJson(region: TestRegion, override: Map<String, String> = emptyMap()): String {
        val fields = linkedMapOf(
            "id" to "\"${region.id}\"",
            "name" to "\"${region.name}\"",
            "country" to "\"${region.country}\"",
            "bbox" to region.box.joinToString(prefix = "[", postfix = "]"),
            "polygon" to "[${ring(region.box)}]",
            "bytes" to region.bytes.toString(),
            "sha256" to "\"${region.sha256}\"",
            "build" to "\"${region.build}\"",
            "maxzoom" to "15",
            "path" to "\"regions/${region.id}/${region.build}.pmtiles\"",
        )
        fields.putAll(override)
        return fields.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.key}\":${it.value}" }
    }

    fun manifestJson(regions: List<TestRegion>, build: String = "20261201", schema: Int = 1): String =
        "{\"schema\":$schema,\"build\":\"$build\",\"regions\":[${regions.joinToString(",") { regionJson(it) }}]}"

    fun signed(json: String): Pair<ByteArray, ByteArray> {
        val bytes = json.toByteArray(Charsets.UTF_8)
        return bytes to sign(bytes)
    }

    /** A region with a small box and some content. */
    fun region(id: String, box: List<Double> = listOf(0.0, 0.0, 1.0, 1.0), text: String = id, build: String = "20261201") =
        TestRegion(id, box, text.repeat(10).toByteArray(), build)
}
