package dev.nightjar.mast.dal.registry.qdb

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.probe.tier.DiffKind
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.ProfileParseResult
import dev.nightjar.mast.dal.registry.profile.QdbSource
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** qdb and F3 map selection by modem build ID. The bridge is a fake that never touches a modem. */
class QdbMatcherTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** Records every call. [file] is what an extraction copies, null makes the extraction fail. */
    private class FakeBridge(var file: ByteArray? = EXTRACTED_BYTES) : QdbBridge {
        val extracts = mutableListOf<Pair<QdbSource, String>>()
        val loads = mutableListOf<String>()
        var loadAnswer = true
        var throwOnLoad = false
        var hangOnExtract = false

        override suspend fun extract(source: QdbSource, path: String, target: File, maxBytes: Long): Boolean {
            extracts += source to path
            if (hangOnExtract) awaitCancellation()
            val bytes = file ?: return false
            if (bytes.size > maxBytes) return false
            target.writeBytes(bytes)
            return true
        }

        override suspend fun load(sha256: String): Boolean {
            loads += sha256
            if (throwOnLoad) throw IOException("socket closed")
            return loadAnswer
        }
    }

    private val reference: DeviceProfile = bundledProfile("oneplus13-cph2649")
    private val referenceMap = F3MapMatch("mpss-de-7.0", 3, "MPSS.DE.7.0", setOf(REFERENCE_SHA))
    private val extractedMap = F3MapMatch("other-modem-1.0", 1, "OTHER.MODEM.1.0", setOf(EXTRACTED_SHA))
    private val bridge = FakeBridge()

    private fun matcher(maps: List<F3MapMatch> = listOf(referenceMap, extractedMap), cache: QdbCache = newCache()) =
        QdbMatcher(bridge, cache, maps, extractTimeoutMs = 1_000L, loadTimeoutMs = 1_000L)

    private fun newCache(): QdbCache = QdbCache(File(temp.root, "qdb"))

    @Test
    fun `a known build selects its qdb, loads it by digest and activates the matching map`() = runTest {
        val result = matcher().match(reference, REFERENCE_BUILD)

        assertThat(result).isEqualTo(
            QdbMatchResult.Matched(REFERENCE_BUILD, REFERENCE_SHA, "mpss-de-7.0", QdbOrigin.KNOWN_BUILD),
        )
        assertThat(bridge.loads).containsExactly(REFERENCE_SHA)
        assertThat(bridge.extracts).isEmpty()
        assertThat(result.declarations).isEmpty()
        assertThat(result.f3MapState).isEqualTo(F3MapState.ACTIVE)
    }

    @Test
    fun `spaces around the build ID do not matter`() = runTest {
        val result = matcher().match(reference, "  $REFERENCE_BUILD\n")

        assertThat(result).isInstanceOf(QdbMatchResult.Matched::class.java)
    }

    @Test
    fun `a known build needs a map whose build prefix fits`() = runTest {
        val wrongPrefix = F3MapMatch("mpss-de-7.0", 3, "MPSS.DE.8.0", setOf(REFERENCE_SHA))

        val result = matcher(maps = listOf(wrongPrefix)).match(reference, REFERENCE_BUILD)

        assertThat(result).isEqualTo(QdbMatchResult.Mismatch(REFERENCE_BUILD, QdbMismatchReason.NO_MAP, REFERENCE_SHA))
        assertThat(bridge.loads).isEmpty()
    }

    @Test
    fun `among fitting maps the highest version wins whatever the order`() = runTest {
        val old = F3MapMatch("mpss-de-7.0-old", 1, "MPSS.DE.7.0", setOf(REFERENCE_SHA))
        val first = matcher(maps = listOf(old, referenceMap)).match(reference, REFERENCE_BUILD)
        val second = matcher(maps = listOf(referenceMap, old)).match(reference, REFERENCE_BUILD)

        assertThat((first as QdbMatchResult.Matched).mapId).isEqualTo("mpss-de-7.0")
        assertThat((second as QdbMatchResult.Matched).mapId).isEqualTo("mpss-de-7.0")
    }

    @Test
    fun `an unknown build extracts the qdb from the profile source and activates the map that lists its hash`() =
        runTest {
            val cache = newCache()

            val result = matcher(cache = cache).match(reference, UNKNOWN_BUILD)

            assertThat(bridge.extracts).containsExactly(QdbSource.MODEM_PARTITION to "image/pakala/qdsp6m.qdb")
            assertThat(result).isEqualTo(
                QdbMatchResult.Matched(UNKNOWN_BUILD, EXTRACTED_SHA, "other-modem-1.0", QdbOrigin.EXTRACTED),
            )
            assertThat(bridge.loads).containsExactly(EXTRACTED_SHA)
            assertThat(cache.contains(EXTRACTED_SHA, Long.MAX_VALUE)).isTrue()
            assertThat(File(temp.root, "qdb/$EXTRACTED_SHA.qdb").readBytes()).isEqualTo(EXTRACTED_BYTES)
        }

    @Test
    fun `the next start on the same build uses the cache and extracts nothing`() = runTest {
        val cache = newCache()
        matcher(cache = cache).match(reference, UNKNOWN_BUILD)
        bridge.extracts.clear()

        val result = matcher(cache = cache).match(reference, UNKNOWN_BUILD)

        assertThat(bridge.extracts).isEmpty()
        assertThat((result as QdbMatchResult.Matched).origin).isEqualTo(QdbOrigin.EXTRACTED)
    }

    @Test
    fun `a damaged cache file is extracted again`() = runTest {
        val cache = newCache()
        matcher(cache = cache).match(reference, UNKNOWN_BUILD)
        File(temp.root, "qdb/$EXTRACTED_SHA.qdb").writeBytes("damaged".toByteArray())
        bridge.extracts.clear()

        val result = matcher(cache = cache).match(reference, UNKNOWN_BUILD)

        assertThat(bridge.extracts).hasSize(1)
        assertThat(result).isInstanceOf(QdbMatchResult.Matched::class.java)
    }

    @Test
    fun `an extracted qdb that no map lists turns F3 off`() = runTest {
        bridge.file = "a qdb that no map knows".toByteArray()

        val result = matcher().match(reference, UNKNOWN_BUILD)

        assertThat(result).isInstanceOf(QdbMatchResult.Mismatch::class.java)
        assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.NO_MAP)
        assertThat(bridge.loads).isEmpty()
    }

    @Test
    fun `a failed extraction turns F3 off and leaves no partial file`() = runTest {
        bridge.file = null

        val result = matcher().match(reference, UNKNOWN_BUILD)

        assertThat(result).isEqualTo(QdbMatchResult.Mismatch(UNKNOWN_BUILD, QdbMismatchReason.EXTRACTION_FAILED))
        assertThat(File(temp.root, "qdb").listFiles().orEmpty().filter { it.name.endsWith(".partial") }).isEmpty()
    }

    @Test
    fun `an extraction that does not end in time turns F3 off`() = runTest {
        bridge.hangOnExtract = true

        val result = matcher().match(reference, UNKNOWN_BUILD)

        assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.EXTRACTION_FAILED)
    }

    @Test
    fun `an empty extracted file turns F3 off`() = runTest {
        bridge.file = ByteArray(0)

        val result = matcher().match(reference, UNKNOWN_BUILD)

        assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.EXTRACTION_FAILED)
    }

    @Test
    fun `no build ID turns F3 off without any bridge call`() = runTest {
        for (raw in listOf(null, "", "   ", "BUILD\u0000ID")) {
            val result = matcher().match(reference, raw)

            assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.NO_BUILD_ID)
        }
        assertThat(bridge.extracts).isEmpty()
        assertThat(bridge.loads).isEmpty()
    }

    @Test
    fun `a mismatch makes every F3 capability unavailable with reason qdb mismatch`() = runTest {
        bridge.file = null

        val result = matcher().match(reference, UNKNOWN_BUILD)

        assertThat(
            result.declarations.keys,
        ).containsExactly(CapabilityId("data.qdb.matched"), CapabilityId("data.f3_map"))
        result.declarations.values.forEach {
            assertThat(it.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(it.reasonKey).isEqualTo(CapabilityReasons.QDB_MISMATCH)
        }
        assertThat(result.f3MapState).isEqualTo(F3MapState.NONE)
        assertThat(result.buildId).isEqualTo(UNKNOWN_BUILD)
    }

    @Test
    fun `the bridge refusing the load turns F3 off`() = runTest {
        bridge.loadAnswer = false

        val result = matcher().match(reference, REFERENCE_BUILD)

        assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.LOAD_REFUSED)
    }

    @Test
    fun `a bridge error on load turns F3 off`() = runTest {
        bridge.throwOnLoad = true

        val result = matcher().match(reference, REFERENCE_BUILD)

        assertThat((result as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.LOAD_REFUSED)
    }

    @Test
    fun `the bridge loading another qdb than the selected one turns F3 off`() = runTest {
        val m = matcher()
        val matched = m.match(reference, REFERENCE_BUILD)

        assertThat(m.verifyLoaded(matched, REFERENCE_SHA)).isEqualTo(matched)
        val other = m.verifyLoaded(matched, EXTRACTED_SHA)
        assertThat((other as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.LOADED_DIFFERS)
        assertThat(other.declarations).isNotEmpty()
        val none = m.verifyLoaded(matched, null)
        assertThat((none as QdbMatchResult.Mismatch).reason).isEqualTo(QdbMismatchReason.LOADED_DIFFERS)
    }

    @Test
    fun `a mismatch stays a mismatch when the bridge reports a digest`() {
        val mismatch = QdbMatchResult.Mismatch(UNKNOWN_BUILD, QdbMismatchReason.NO_MAP)

        assertThat(matcher().verifyLoaded(mismatch, REFERENCE_SHA)).isEqualTo(mismatch)
    }

    @Test
    fun `a modem update changes the result and the probe diff records it`() = runTest {
        val before = matcher().match(reference, REFERENCE_BUILD)
        bridge.file = null
        val after = matcher().match(reference, UNKNOWN_BUILD)

        val entry = QdbMatcher.diffEntry(before, after)

        assertThat(entry).isNotNull()
        assertThat(entry!!.kind).isEqualTo(DiffKind.FACT)
        assertThat(entry.item).isEqualTo(QdbMatcher.DIFF_ITEM)
        assertThat(entry.from).startsWith("matched mpss-de-7.0")
        assertThat(entry.to).isEqualTo("mismatch extraction_failed")
        assertThat(QdbMatcher.diffEntry(after, after)).isNull()
    }

    @Test
    fun `the bundled F3 map gives its match block`() {
        val file = File(assetsDir(), "f3maps/mpss-de-7.0.json")

        val match = F3MapIndex.parse(LintSource("f3maps/mpss-de-7.0.json", file.readBytes()))

        assertThat(match).isNotNull()
        assertThat(match!!.mapId).isEqualTo("mpss-de-7.0")
        assertThat(match.buildPrefix).isEqualTo("MPSS.DE.7.0")
        assertThat(match.qdbSha256).contains(REFERENCE_SHA)
    }

    @Test
    fun `a damaged map file gives no match block`() {
        for (text in listOf(
            "{",
            "[]",
            """{"map":"x","version":1}""",
            """{"map":"x","version":1,"qdb_match":{"build_prefix":"A","qdb_sha256":["nothex"]}}""",
        )) {
            assertThat(F3MapIndex.parse(LintSource("f3maps/x.json", text.toByteArray()))).isNull()
        }
    }

    @Test
    fun `the cache keeps a bounded number of databases and always the newest`() {
        val cache = QdbCache(File(temp.root, "bounded"), maxEntries = 2)
        val digests = (1..3).map { i ->
            val partial = cache.newPartialFile()
            partial.writeBytes("database $i".toByteArray())
            File(temp.root, "bounded").listFiles()?.forEach { it.setLastModified(i * 1_000L) }
            checkNotNull(cache.commit(partial, Long.MAX_VALUE))
        }

        val kept = File(temp.root, "bounded").listFiles().orEmpty().filter { it.name.endsWith(".qdb") }.map { it.name }
        assertThat(kept).hasSize(2)
        assertThat(kept).contains("${digests.last()}.qdb")
    }

    @Test
    fun `the cache refuses files over the size limit`() {
        val cache = newCache()
        val partial = cache.newPartialFile()
        partial.writeBytes(ByteArray(10))

        assertThat(cache.commit(partial, maxBytes = 5)).isNull()
        assertThat(partial.exists()).isFalse()
    }

    @Test
    fun `a damaged build record is ignored`() {
        val cache = newCache()
        assertThat(cache.rememberBuild(UNKNOWN_BUILD, "not a digest")).isFalse()
        assertThat(cache.digestForBuild(UNKNOWN_BUILD)).isNull()
        assertThat(cache.rememberBuild(UNKNOWN_BUILD, EXTRACTED_SHA)).isTrue()
        assertThat(cache.digestForBuild(UNKNOWN_BUILD)).isEqualTo(EXTRACTED_SHA)
    }

    private companion object {
        const val REFERENCE_BUILD = "MPSS.DE.7.0-02698-PAKALA_GEN_PACK-1.105244.225"
        const val REFERENCE_SHA = "5bedca35748ac8cc808aab2f1f7dff50d7aa05300eeca5fec75b17b93ed1473c"
        const val UNKNOWN_BUILD = "MPSS.DE.7.0-99999-TEST_PACK-1.0"
        val EXTRACTED_BYTES: ByteArray = "synthetic qdb for the test".toByteArray()
        val EXTRACTED_SHA: String = MessageDigest.getInstance("SHA-256").digest(EXTRACTED_BYTES)
            .joinToString("") { "%02x".format(it) }

        fun assetsDir(): File {
            var dir: File? = File("").absoluteFile
            while (dir != null) {
                val candidate = File(dir, "profiles/src/main/assets")
                if (candidate.isDirectory) return candidate
                dir = dir.parentFile
            }
            error("profiles/src/main/assets not found above ${File("").absolutePath}")
        }

        fun bundledProfile(id: String): DeviceProfile {
            val name = "devices/$id.json"
            return when (val r = DeviceProfileParser.parse(name, File(assetsDir(), name).readBytes())) {
                is ProfileParseResult.Parsed -> r.profile
                is ProfileParseResult.Invalid -> error("$name does not parse: ${r.problems}")
            }
        }
    }
}
