package dev.nightjar.mast.quality.tests.tamper

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.Ed25519DataVerifier
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.dal.registry.profile.ProfileLoadReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The signed device profiles and F3 maps of the installed app: a file or its `.sig` file changed by
 * one byte is refused.
 *
 * The test opens the installed app APK read-only (its path comes from `pm path` as the shell UID)
 * and runs the real device profile loader with the real bundled data signing key over the real
 * signed files. A first load must accept at least one profile, because a test with nothing signed
 * proves nothing. Then, for each accepted file, each tamper case changes one copy in memory and
 * loads again:
 * - the changed file is refused with a signature problem and never accepted,
 * - every other file that the first load accepted is still accepted. For an F3 map, only the
 *   profiles that name that map may also drop out, because their map is now missing.
 *
 * Tamper cases: the first, middle and last byte of the file, one added byte, the first and last
 * byte of the signature, a signature one byte short and one byte long.
 *
 * Gaps that this test states and does not check, because the app does not have them yet:
 * - The loader keeps no previous good copy. The files come only from the APK, so a refused file is
 *   left out and the device runs as if it had no profile for it.
 * - No loader reports a pipeline health event with the detail code `data_signature_invalid`. The
 *   refusal shows only in the load report.
 * - The analyzer bundles and the SUCI scheme table have no signature check at all.
 *
 * The test reads only. It writes nothing on the device, so it may run on any phone with the app.
 */
@RunWith(AndroidJUnit4::class)
class BundledDataTamperTest {

    private lateinit var apk: ApkAssetSource

    @Before
    fun openApk() {
        apk = ApkAssetSource.openApp()
    }

    @After
    fun closeApk() {
        if (::apk.isInitialized) apk.close()
    }

    @Test
    fun aProfileOrSignatureChangedByOneByteIsRefusedAndTheOthersStay() {
        val baseline = load(apk)
        val profiles = baseline.accepted.map { it.file }
        assertTrue("The app has no accepted signed profile: ${baseline.problems}", profiles.isNotEmpty())

        val failures = mutableListOf<String>()
        for (file in profiles) {
            for (case in TamperCase.entries) {
                val report = load(TamperedSource(apk, case.path(file), case.change))
                failures += refusalProblems(report, file, case)
                val lost = profiles.filter { it != file && report.accepted.none { a -> a.file == it } }
                if (lost.isNotEmpty()) failures += "$file ${case.name}: other profiles were refused too: $lost"
            }
        }
        assertTrue("${failures.size} failures:\n" + failures.take(MAX_LISTED).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun anF3MapChangedByOneByteIsRefused() {
        val maps = apk.list(F3MAPS).filter { it.endsWith(JSON) }.map { "$F3MAPS/$it" }
        val baseline = load(apk)
        val acceptedMaps = maps.filter { map -> baseline.rejected.none { it.file == map } }
        assertTrue("The app has no accepted signed F3 map.", acceptedMaps.isNotEmpty())

        val failures = mutableListOf<String>()
        for (map in acceptedMaps) {
            for (case in TamperCase.entries) {
                val report = load(TamperedSource(apk, case.path(map), case.change))
                failures += refusalProblems(report, map, case)
            }
        }
        assertTrue("${failures.size} failures:\n" + failures.take(MAX_LISTED).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun theTamperCasesChangeTheBytes() {
        val bytes = ByteArray(SIGNATURE_BYTES) { it.toByte() }
        TamperCase.entries.forEach { case ->
            val changed = case.change(bytes)
            assertTrue("${case.name} changed nothing", !changed.contentEquals(bytes))
        }
        assertEquals(SIGNATURE_BYTES - 1, TamperCase.SIG_SHORT.change(bytes).size)
        assertEquals(SIGNATURE_BYTES + 1, TamperCase.SIG_LONG.change(bytes).size)
        assertEquals(0, TamperCase.FILE_FIRST.change(ByteArray(0)).size)
    }

    /** The problems when [file] is not refused for its signature after [case]. */
    private fun refusalProblems(report: ProfileLoadReport, file: String, case: TamperCase): List<String> {
        val out = mutableListOf<String>()
        if (report.accepted.any { it.file == file }) out += "$file ${case.name}: the changed file was accepted"
        val problems = report.rejected.filter { it.file == file }.flatMap { it.problems }
        if (problems.none { it.message.contains(SIGNATURE_WORD, ignoreCase = true) }) {
            out += "$file ${case.name}: no signature problem, only $problems"
        }
        return out
    }

    private fun load(source: ProfileAssetSource): ProfileLoadReport =
        DeviceProfileLoader.withBundledKey(source, ProfileLinter()).load()

    /** How one test case changes one copy of a file or of its signature. */
    private enum class TamperCase(val onSignature: Boolean, val change: (ByteArray) -> ByteArray) {
        FILE_FIRST(false, { flip(it, 0) }),
        FILE_MIDDLE(false, { flip(it, it.size / 2) }),
        FILE_LAST(false, { flip(it, it.size - 1) }),
        FILE_ADDED_BYTE(false, { it + ADDED }),
        SIG_FIRST(true, { flip(it, 0) }),
        SIG_LAST(true, { flip(it, it.size - 1) }),
        SIG_SHORT(true, { it.copyOf((it.size - 1).coerceAtLeast(0)) }),
        SIG_LONG(true, { it + ADDED }),
        ;

        fun path(file: String): String = if (onSignature) file + Ed25519DataVerifier.SIGNATURE_SUFFIX else file
    }

    /** [delegate] with one file, [path], changed by [change]. */
    private class TamperedSource(
        private val delegate: ProfileAssetSource,
        private val path: String,
        private val change: (ByteArray) -> ByteArray,
    ) : ProfileAssetSource {
        override fun list(dir: String): List<String> = delegate.list(dir)

        override fun read(path: String, maxBytes: Int): AssetRead {
            if (path != this.path) return delegate.read(path, maxBytes)
            val read = delegate.read(path, maxBytes)
            if (read !is AssetRead.Bytes) return read
            val changed = change(read.bytes)
            // A changed copy over the limit reads as too large, as a real file of that size would.
            return if (changed.size > maxBytes) AssetRead.TooLarge else AssetRead.Bytes(changed)
        }
    }

    private companion object {
        const val F3MAPS = "f3maps"
        const val JSON = ".json"
        const val SIGNATURE_WORD = "signature"
        const val SIGNATURE_BYTES = 64
        const val MAX_LISTED = 20
        const val ADDED: Byte = 0x20

        fun flip(bytes: ByteArray, index: Int): ByteArray {
            if (index !in bytes.indices) return bytes.copyOf()
            return bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
        }
    }
}
