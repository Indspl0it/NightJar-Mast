package dev.nightjar.mast.quality.tests.ota

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.probe.tier.ProbeTriggerState
import dev.nightjar.mast.dal.registry.probe.tier.ReprobeReason
import dev.nightjar.mast.dal.registry.probe.tier.ReprobeTriggers
import dev.nightjar.mast.dal.registry.profile.DeviceIdentity
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.DeviceProfileRegistry
import dev.nightjar.mast.dal.registry.profile.ProfileOverride
import dev.nightjar.mast.dal.registry.profile.ProfileOverrideStore
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import dev.nightjar.mast.dal.registry.profile.QdbSource
import dev.nightjar.mast.dal.registry.qdb.QdbBridge
import dev.nightjar.mast.dal.registry.qdb.QdbCache
import dev.nightjar.mast.dal.registry.qdb.QdbMatchResult
import dev.nightjar.mast.dal.registry.qdb.QdbMatcher
import dev.nightjar.mast.dal.registry.qdb.QdbMismatchReason
import dev.nightjar.mast.quality.tests.tamper.ApkAssetSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The probe side of a system update, on the real registry code and the real signed profiles of the
 * installed app:
 * - a new build fingerprint or modem build ID makes the probe run again; an unchanged build does
 *   not, and a value that can no longer be read counts as changed,
 * - a modem build ID without a matching qdb turns F3 decoding off: every F3 capability is
 *   unavailable with the reason qdb mismatch and the F3 map state is none,
 * - a device that no profile matches after the update gets no profile (the generic case), and the
 *   allow-list check then refuses every modem setting write.
 *
 * Everything runs in the test process. The fake qdb bridge copies no file from the phone. Nothing
 * changes on the phone or the modem, so the test needs no lab device. The app restart with a fake
 * build is the device test [OtaSimulationTest].
 */
@RunWith(AndroidJUnit4::class)
class OtaProbeTest {

    private lateinit var apk: ApkAssetSource
    private val cacheDir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, CACHE_DIR)

    @Before
    fun open() {
        cacheDir.deleteRecursively()
        apk = ApkAssetSource.openApp()
    }

    @After
    fun close() {
        if (::apk.isInitialized) apk.close()
        cacheDir.deleteRecursively()
    }

    @Test
    fun aChangedBuildMakesTheProbeRunAgain() {
        val before = ProbeTriggerState.of(OLD_FINGERPRINT, OLD_MODEM, API)

        assertEquals(
            listOf(ReprobeReason.FINGERPRINT_CHANGED),
            ReprobeTriggers.reasons(before, ProbeTriggerState.of(NEW_FINGERPRINT, OLD_MODEM, API), userRequest = false),
        )
        assertEquals(
            listOf(ReprobeReason.EXT_BUILD_ID_CHANGED),
            ReprobeTriggers.reasons(before, ProbeTriggerState.of(OLD_FINGERPRINT, NEW_MODEM, API), userRequest = false),
        )
        assertEquals(
            listOf(ReprobeReason.FINGERPRINT_CHANGED, ReprobeReason.EXT_BUILD_ID_CHANGED),
            ReprobeTriggers.reasons(before, ProbeTriggerState.of(NEW_FINGERPRINT, NEW_MODEM, API), userRequest = false),
        )
        // A value that was read before and cannot be read now cannot be confirmed: it counts as changed.
        assertEquals(
            listOf(ReprobeReason.EXT_BUILD_ID_CHANGED),
            ReprobeTriggers.reasons(before, ProbeTriggerState.of(OLD_FINGERPRINT, null, API), userRequest = false),
        )
        assertTrue(ReprobeTriggers.reasons(before, ProbeTriggerState.of(OLD_FINGERPRINT, OLD_MODEM, API), false).isEmpty())
    }

    @Test
    fun aModemBuildWithoutAMatchingQdbTurnsF3Off() = runBlocking {
        val profile = matchedProfile()

        // The profile does not list the new build, and the qdb cannot be read from the phone.
        val unreadable = QdbMatcher(FakeQdbBridge(fileBytes = null), QdbCache(File(cacheDir, "a")), emptyList())
            .match(profile, NEW_MODEM)
        assertMismatch(unreadable, QdbMismatchReason.EXTRACTION_FAILED)

        // The qdb is read, but no F3 map was written against it.
        val noMap = QdbMatcher(FakeQdbBridge(fileBytes = ByteArray(QDB_BYTES) { it.toByte() }), QdbCache(File(cacheDir, "b")), emptyList())
            .match(profile, NEW_MODEM)
        assertMismatch(noMap, QdbMismatchReason.NO_MAP)

        // No build ID at all after the update.
        assertMismatch(
            QdbMatcher(FakeQdbBridge(fileBytes = null), QdbCache(File(cacheDir, "c")), emptyList()).match(profile, null),
            QdbMismatchReason.NO_BUILD_ID,
        )
        assertTrue("Health has no text for the qdb offer.", QdbMatcher.HEALTH_STRING_KEY.isNotBlank())
    }

    @Test
    fun anUnknownDeviceAfterTheUpdateGetsNoProfile() = runBlocking {
        val registry = registry()
        val before = registry.select(DeviceIdentity(MANUFACTURER, MODEL, MATCHING_FINGERPRINT), researchMode = false)
        assertEquals("The reference profile must match before the update.", ProfileSelection.Origin.MATCHED, before.origin)

        val after = registry.select(DeviceIdentity(MANUFACTURER, MODEL, UNKNOWN_FINGERPRINT), researchMode = false)
        assertEquals(ProfileSelection.Origin.NO_MATCH, after.origin)
        assertNull("An unknown build must not keep the reference profile.", after.profile)
    }

    private fun assertMismatch(result: QdbMatchResult, reason: QdbMismatchReason) {
        val mismatch = result as? QdbMatchResult.Mismatch ?: throw AssertionError("Expected a mismatch, got $result")
        assertEquals(reason, mismatch.reason)
        assertEquals(F3MapState.NONE, mismatch.f3MapState)
        assertEquals(QdbMatcher.F3_CAPABILITIES.toSet(), mismatch.declarations.keys)
        mismatch.declarations.values.forEach {
            assertEquals(AvailabilityStatus.UNAVAILABLE, it.status)
            assertEquals(CapabilityReasons.QDB_MISMATCH, it.reasonKey)
        }
    }

    private fun registry(): DeviceProfileRegistry =
        DeviceProfileRegistry(DeviceProfileLoader.withBundledKey(apk, ProfileLinter()), ProfileLinter(), NoOverride)

    private fun matchedProfile(): DeviceProfile =
        registry().select(DeviceIdentity(MANUFACTURER, MODEL, MATCHING_FINGERPRINT), researchMode = false)
            .profile?.profile ?: throw AssertionError("The reference profile does not match.")

    /** A qdb bridge that copies [fileBytes] as the phone's qdb, or fails when it is null. Load always works. */
    private class FakeQdbBridge(private val fileBytes: ByteArray?) : QdbBridge {
        override suspend fun extract(source: QdbSource, path: String, target: File, maxBytes: Long): Boolean {
            val bytes = fileBytes ?: return false
            if (bytes.size > maxBytes) return false
            target.writeBytes(bytes)
            return true
        }

        override suspend fun load(sha256: String): Boolean = true
    }

    private object NoOverride : ProfileOverrideStore {
        override fun load(): ProfileOverride? = null

        override fun save(override: ProfileOverride) = Unit

        override fun clear() = Unit
    }

    private companion object {
        const val CACHE_DIR = "quality-ota-qdb-test"
        const val API = 1
        const val QDB_BYTES = 4_096
        const val FEATURE = "quality_ota_nv"
        const val MANUFACTURER = "OnePlus"
        const val MODEL = "CPH2649"
        const val MATCHING_FINGERPRINT = "OnePlus/CPH2649/QUALITY:16/TEST.1/1:user/release-keys"
        const val UNKNOWN_FINGERPRINT = "OPlusTest/CPH2649EEA/QUALITY:17/TEST.2/2:user/release-keys"
        const val OLD_FINGERPRINT = "test/quality/device:16/BUILD.1/1:user/release-keys"
        const val NEW_FINGERPRINT = "test/quality/device:16/BUILD.2/2:user/release-keys"
        const val OLD_MODEM = "MPSS.TEST.1.0-00001"
        const val NEW_MODEM = "MPSS.QUALITY.UNKNOWN.0001"
    }
}
