package dev.nightjar.mast.app.wiring.bridge

import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.dal.api.model.MaskSet as ProbeMaskSet
import dev.nightjar.mast.app.wiring.probe.BridgeModemCommandChannel
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DeviceIdentity
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.dal.registry.profile.QdbEntry
import dev.nightjar.mast.dal.registry.profile.QdbRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.MaskSet
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppBridgeSessionConfigSourceTest {
    private val reasons = mutableListOf<String>()

    private val oemSha = "11".repeat(32)
    private val mainSha = "ab".repeat(32)
    private val entries = listOf(
        QdbEntry(guid = "0f".repeat(16), sha256 = oemSha, buildId = null, role = QdbRole.MODEM_OEM),
        QdbEntry(guid = "a0".repeat(16), sha256 = mainSha, buildId = "MPSS.TEST.1.0", role = QdbRole.MAIN),
    )
    private val profile = requireNotNull(SignedProfile.of(byteArrayOf(1, 2, 3), ByteArray(64) { 7 }, entries))
    private val salt = SaltProvider { ByteArray(SaltProvider.SALT_BYTES) { 5 } }
    private val app = AppIdentity(appVersion = "1.0", appUid = 10_123, certPin = ByteArray(32) { 9 })

    private fun source(
        profiles: SignedProfileSource = SignedProfileSource { profile },
        saltProvider: SaltProvider? = salt,
        identity: () -> AppIdentity = { app },
        mask: BridgeMaskSetSource = BridgeMaskSetSource { BridgeMaskSelection.DEFAULT },
    ) = AppBridgeSessionConfigSource(
        profiles = profiles,
        salt = saltProvider,
        identity = identity,
        maskSet = mask,
        ioDispatcher = Dispatchers.Unconfined,
        log = BridgeConfigLog { reasons += it },
    )

    @Test
    fun all_parts_give_a_config_the_bridge_accepts() = runTest {
        val config = assertNotNull(source().current())

        assertNull(config.problem())
        assertEquals("1.0", config.appVersion)
        assertEquals(10_123, config.appUid)
        assertContentEquals(byteArrayOf(1, 2, 3), config.profileBytes)
        assertContentEquals(ByteArray(64) { 7 }, config.profileSig)
        assertContentEquals(ByteArray(32) { 0xab.toByte() }, config.qdbSha256)
        assertEquals(2, config.qdbs.size)
        // The set that the app wants anyway, so a reconnect does not restart the bridge logger.
        assertEquals(MaskSet.MASK_SET_STANDARD, config.maskSet)
        assertTrue(reasons.isEmpty())
    }

    @Test
    fun a_missing_part_gives_no_config_and_one_reason() = runTest {
        assertNull(source(profiles = SignedProfileSource { null }).current())
        assertNull(source(saltProvider = null).current())
        assertNull(source(saltProvider = SaltProvider { error("keystore") }).current())
        assertNull(source(identity = { app.copyWithPin(null) }).current())
        assertNull(source(identity = { error("package manager") }).current())
        assertEquals(
            listOf(
                AppBridgeSessionConfigSource.REASON_NO_PROFILE,
                AppBridgeSessionConfigSource.REASON_NO_SALT,
                AppBridgeSessionConfigSource.REASON_SALT_FAILED,
                AppBridgeSessionConfigSource.REASON_NO_CERT_PIN,
                AppBridgeSessionConfigSource.REASON_NO_CERT_PIN,
            ),
            reasons,
        )
    }

    @Test
    fun values_the_bridge_refuses_give_no_config() = runTest {
        assertNull(source(saltProvider = SaltProvider { ByteArray(16) }).current())
        assertNull(
            source(mask = BridgeMaskSetSource { BridgeMaskSelection(MaskSet.MASK_SET_CUSTOM) }).current(),
        )
        assertEquals(listOf("config_salt_length", "config_custom_mask_empty"), reasons)
    }

    @Test
    fun the_mode_mask_set_is_used_and_a_failing_mode_source_gives_the_standard_set() = runTest {
        val research = source(mask = BridgeMaskSetSource { BridgeMaskSelection(MaskSet.MASK_SET_RESEARCH) })
        assertEquals(MaskSet.MASK_SET_RESEARCH, assertNotNull(research.current()).maskSet)
        val failing = source(mask = BridgeMaskSetSource { error("settings") })
        assertEquals(MaskSet.MASK_SET_STANDARD, assertNotNull(failing.current()).maskSet)
    }

    @Test
    fun subscribe_sends_the_set_that_the_ota_log_check_applies_so_a_reconnect_does_not_restart_the_logger() = runTest {
        // The OTA log mode check applies the mask set named "standard".
        val wanted = BridgeModemCommandChannel.maskFor(ProbeMaskSet("standard"))
        assertEquals(wanted, assertNotNull(source().current()).maskSet)
    }

    @Test
    fun the_same_reason_is_logged_once_until_it_changes() = runTest {
        var ready = false
        val source = source(profiles = SignedProfileSource { if (ready) profile else null })
        assertNull(source.current())
        assertNull(source.current())
        ready = true
        assertNotNull(source.current())
        ready = false
        assertNull(source.current())
        assertEquals(
            listOf(AppBridgeSessionConfigSource.REASON_NO_PROFILE, AppBridgeSessionConfigSource.REASON_NO_PROFILE),
            reasons,
        )
    }

    @Test
    fun the_main_database_is_the_main_role_or_the_first_entry() {
        assertContentEquals(ByteArray(32) { 0xab.toByte() }, profile.mainQdbSha256)
        val noRole = entries.map { it.copy(role = null) }
        val first = assertNotNull(SignedProfile.of(byteArrayOf(1), byteArrayOf(2), noRole))
        assertContentEquals(ByteArray(32) { 0x11 }, first.mainQdbSha256)
        assertEquals(16, first.qdbs.first().guid.size)
        assertEquals(32, first.qdbs.first().sha256.size)
    }

    @Test
    fun bad_profile_parts_give_no_signed_profile() {
        assertNull(SignedProfile.of(byteArrayOf(), byteArrayOf(2), entries))
        assertNull(SignedProfile.of(byteArrayOf(1), byteArrayOf(), entries))
        assertNull(SignedProfile.of(byteArrayOf(1), byteArrayOf(2), emptyList()))
        val badGuid = entries.first().copy(guid = "zz".repeat(16))
        val shortSha = entries.first().copy(sha256 = "ab")
        assertNull(SignedProfile.of(byteArrayOf(1), byteArrayOf(2), listOf(badGuid)))
        assertNull(SignedProfile.of(byteArrayOf(1), byteArrayOf(2), listOf(shortSha)))
    }

    @Test
    fun hex_decodes_only_exact_lengths() {
        assertContentEquals(byteArrayOf(0x00, 0x7f, 0x80.toByte(), 0xff.toByte()), Hex.decode("007F80ff", 4))
        assertNull(Hex.decode("007f80", 4))
        assertNull(Hex.decode("007f80ff00", 4))
        assertNull(Hex.decode("0g7f80ff", 4))
        assertContentEquals(byteArrayOf(), Hex.decode("", 0))
    }

    @Test
    fun the_bundled_source_gives_nothing_without_a_verified_profile_and_scans_once() {
        var reads = 0
        val assets = object : ProfileAssetSource {
            override fun list(dir: String): List<String> {
                reads++
                return emptyList()
            }

            override fun read(path: String, maxBytes: Int): AssetRead = AssetRead.Absent
        }
        val bundled = BundledSignedProfileSource(
            source = assets,
            identity = { DeviceIdentity("OnePlus", "TEST", "test/fingerprint") },
            loader = DeviceProfileLoader(assets, verifier = null, linter = ProfileLinter()),
        )
        assertNull(bundled.current())
        val afterFirst = reads
        assertNull(bundled.current())
        assertEquals(afterFirst, reads)
    }

    private fun AppIdentity.copyWithPin(pin: ByteArray?) = AppIdentity(appVersion, appUid, pin)
}
