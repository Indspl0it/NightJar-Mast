package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The loader keeps only signed, valid profiles and F3 maps that the real linter accepts. A bad file
 * is left out as if absent and its problems are reported for the Health screen.
 */
class DeviceProfileLoaderTest {

    private val signer = TestSigner()
    private val source = FakeAssetSource()
    private val linting = TestLinting()

    private fun loader(verifier: DataSignatureVerifier? = signer.verifier, linter: TestLinting = linting) =
        DeviceProfileLoader(source, verifier, linter.linter)

    /** Each id gets its own model, so two fixture profiles never overlap. */
    private fun json(id: String): String = ProfileFixtures.profileJson(id = id, models = listOf("model-$id"))

    private fun addSigned(id: String, bytes: ByteArray = json(id).toByteArray()) =
        source.addProfile("$id.json", bytes, signer)

    private fun messagesOf(report: ProfileLoadReport, file: String): List<String> =
        report.rejected.single { it.file == file }.problems.map { it.message }

    private companion object {
        const val NO_MATCH = "The signature does not match the file."
        const val MAP_FILE = "f3maps/test-modem-1.0.json"
    }

    @Test
    fun aSignedValidProfileWithItsMapIsAccepted() {
        source.addMap(signer)
        addSigned("test-phone")
        val report = loader().load()
        assertThat(report.accepted.map { it.file }).containsExactly("devices/test-phone.json")
        assertThat(report.accepted.single().profile.profile).isEqualTo("test-phone")
        assertThat(report.rejected).isEmpty()
        assertThat(report.lintProfiles.map { it.name }).containsExactly("devices/test-phone.json")
        assertThat(report.lintMaps.map { it.name }).containsExactly(MAP_FILE)
        assertThat(linting.contractCalls).isGreaterThan(0)
    }

    @Test
    fun aProfileWithoutItsMapIsRejectedByTheLinter() {
        addSigned("test-phone")
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(report.rejected.single().problems.map { it.pointer }).contains("/qdb/f3_map")
    }

    @Test
    fun anUnsignedOrChangedMapIsRejectedAndItsProfilesWithIt() {
        source.addMap(signer = null)
        addSigned("test-phone")
        val unsigned = loader().load()
        assertThat(messagesOf(unsigned, MAP_FILE)).containsExactly("The signature file is missing.")
        assertThat(unsigned.accepted).isEmpty()

        source.addMap(signer)
        source.files[MAP_FILE] = ProfileFixtures.mapJson().replace("proven", "pending").toByteArray()
        val changed = loader().load()
        assertThat(messagesOf(changed, MAP_FILE)).containsExactly(NO_MATCH)
        assertThat(changed.accepted).isEmpty()
    }

    @Test
    fun aMapThatFailsTheLinterIsRejectedAndShownOnHealth() {
        val badMap = ProfileFixtures.mapJson().replace("RegistrationState", "NoSuchBody")
        source.addMap(signer, badMap.toByteArray())
        addSigned("test-phone")
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(report.rejected.map { it.file }).containsExactly("devices/test-phone.json", MAP_FILE).inOrder()
        assertThat(report.rejected.last().problems).isNotEmpty()
    }

    @Test
    fun onlyJsonFilesInTheTwoFoldersAreRead() {
        source.addMap(signer)
        addSigned("test-phone")
        source.files["devices/readme.txt"] = byteArrayOf(1)
        source.files["devices/.json"] = byteArrayOf(1)
        source.files["devices/sub/other.json"] = ProfileFixtures.profileBytes("other")
        source.files["schema/test-phone.json"] = byteArrayOf(1)
        val report = loader().load()
        assertThat(report.accepted.map { it.file }).containsExactly("devices/test-phone.json")
        assertThat(report.rejected).isEmpty()
    }

    @Test
    fun anEmptyOrAbsentFolderGivesAnEmptyReport() {
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(report.rejected).isEmpty()
        assertThat(report.problems).isEmpty()
    }

    @Test
    fun aMissingSignatureRejectsTheFile() {
        source.addMap(signer)
        source.addProfile("test-phone.json", json("test-phone").toByteArray(), signer = null)
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(messagesOf(report, "devices/test-phone.json")).containsExactly("The signature file is missing.")
    }

    @Test
    fun aChangedFileOrAForeignKeyFailsTheSignatureCheck() {
        source.addMap(signer)
        val bytes = json("test-phone").toByteArray()
        addSigned("test-phone", bytes)
        // Change one white-space byte to another white-space byte, so the JSON stays valid and only
        // the signature check can refuse the file. The fixture already has a space at this index,
        // so the byte must change to a tab, not to a space.
        val changed = bytes.copyOf().also {
            val index = it.size - 2
            it[index] = if (it[index] == ' '.code.toByte()) '\t'.code.toByte() else ' '.code.toByte()
        }
        assertThat(changed).isNotEqualTo(bytes)
        source.files["devices/test-phone.json"] = changed
        val tampered = loader().load()
        assertThat(messagesOf(tampered, "devices/test-phone.json")).containsExactly(NO_MATCH)
        assertThat(tampered.lintProfiles).isEmpty()

        addSigned("test-phone", bytes)
        val foreign = loader(verifier = TestSigner().verifier).load()
        assertThat(messagesOf(foreign, "devices/test-phone.json")).containsExactly(NO_MATCH)
        assertThat(messagesOf(foreign, MAP_FILE)).containsExactly(NO_MATCH)
    }

    @Test
    fun aSignatureOfTheWrongSizeIsRefused() {
        addSigned("short-sig")
        source.files["devices/short-sig.json.sig"] = ByteArray(63)
        addSigned("long-sig")
        source.files["devices/long-sig.json.sig"] = ByteArray(65)
        val report = loader().load()
        assertThat(messagesOf(report, "devices/short-sig.json")).containsExactly(NO_MATCH)
        assertThat(messagesOf(report, "devices/long-sig.json")).containsExactly("The signature file is not valid.")
    }

    @Test
    fun withoutASigningKeyEveryFileIsRejected() {
        source.addMap(signer)
        addSigned("test-phone")
        val report = loader(verifier = null).load()
        assertThat(report.accepted).isEmpty()
        assertThat(messagesOf(report, "devices/test-phone.json").single()).contains("signing key")
        assertThat(messagesOf(report, MAP_FILE).single()).contains("signing key")
    }

    @Test
    fun theBundledKeyIsReadFromTheAssets() {
        source.addMap(signer)
        addSigned("test-phone")
        val linter = linting.linter
        source.files[Ed25519DataVerifier.PUBLIC_KEY_ASSET] = (signer.publicKeyText + "\n").toByteArray()
        assertThat(DeviceProfileLoader.withBundledKey(source, linter).load().accepted).hasSize(1)

        source.files[Ed25519DataVerifier.PUBLIC_KEY_ASSET] = "not a key".toByteArray()
        assertThat(DeviceProfileLoader.withBundledKey(source, linter).load().accepted).isEmpty()

        source.files.remove(Ed25519DataVerifier.PUBLIC_KEY_ASSET)
        assertThat(DeviceProfileLoader.withBundledKey(source, linter).load().accepted).isEmpty()

        source.throwing += Ed25519DataVerifier.PUBLIC_KEY_ASSET
        assertThat(DeviceProfileLoader.withBundledKey(source, linter).load().accepted).isEmpty()
    }

    @Test
    fun malformedJsonIsRejectedWithoutACrash() {
        source.addMap(signer)
        addSigned("broken", "{ \"profile\": ".toByteArray())
        addSigned("binary", byteArrayOf(0xFF.toByte(), 0x00, 0x7F))
        addSigned("test-phone")
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("test-phone")
        assertThat(report.rejected.map { it.file })
            .containsExactly("devices/binary.json", "devices/broken.json")
            .inOrder()
    }

    @Test
    fun aFileOverTheSizeLimitIsRejectedUnread() {
        source.files["devices/huge.json"] = ByteArray(DeviceProfileParser.MAX_PROFILE_BYTES + 1)
        val report = loader().load()
        assertThat(messagesOf(report, "devices/huge.json").single()).contains("larger than")
    }

    @Test
    fun theProfileIdMustEqualTheFileName() {
        source.addMap(signer)
        source.addProfile("other-name.json", json("test-phone").toByteArray(), signer)
        val report = loader().load()
        assertThat(report.rejected.single().problems.map { it.pointer }).contains("/profile")
        assertThat(report.accepted).isEmpty()
    }

    @Test
    fun aProfileThatFailsTheLinterIsNotUsedAndItsMessageIsKept() {
        source.addMap(signer)
        val lintFails = ProfileFixtures.profileJson(
            id = "lint-fails",
            models = listOf("model-lint-fails"),
            f3Map = ProfileFixtures.MISSING_F3_MAP,
        )
        addSigned("lint-fails", lintFails.toByteArray())
        addSigned("test-phone")
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("test-phone")
        val problem = report.rejected.single().problems.single()
        assertThat(problem.file).isEqualTo("devices/lint-fails.json")
        assertThat(problem.pointer).isEqualTo("/qdb/f3_map")
        assertThat(problem.message).contains(ProfileFixtures.MISSING_F3_MAP)
        assertThat(report.problems).containsExactly(problem)
    }

    @Test
    fun overlappingProfilesAreBothRejected() {
        source.addMap(signer)
        addSigned("first", ProfileFixtures.profileJson(id = "first").toByteArray())
        addSigned("second", ProfileFixtures.profileJson(id = "second").toByteArray())
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        report.rejected.forEach { rejected ->
            assertThat(rejected.problems.map { it.pointer }).contains("/match")
        }
        assertThat(report.rejected).hasSize(2)
    }

    @Test
    fun aLinterCrashRejectsEveryLintedFileNotTheApp() {
        source.addMap(signer)
        addSigned("test-phone")
        val report = loader(linter = TestLinting(crash = true)).load()
        assertThat(report.accepted).isEmpty()
        assertThat(messagesOf(report, "devices/test-phone.json").single()).contains("IllegalStateException")
        assertThat(messagesOf(report, MAP_FILE).single()).contains("IllegalStateException")
    }

    @Test
    fun readFailuresRejectOnlyTheAffectedFile() {
        source.addMap(signer)
        addSigned("io-fails")
        addSigned("sig-fails")
        addSigned("throws")
        addSigned("test-phone")
        source.failing += "devices/io-fails.json"
        source.failing += "devices/sig-fails.json.sig"
        source.throwing += "devices/throws.json"
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("test-phone")
        assertThat(messagesOf(report, "devices/io-fails.json").single()).contains("could not be read")
        assertThat(messagesOf(report, "devices/sig-fails.json").single()).contains("signature file could not be read")
        assertThat(messagesOf(report, "devices/throws.json").single()).contains("could not be read")
    }

    @Test
    fun filesPastTheCountLimitAreRejected() {
        val count = DeviceProfileLoader.MAX_FILES_PER_FOLDER + 2
        (1..count).forEach { source.files["devices/p${it.toString().padStart(3, '0')}.json"] = byteArrayOf(1) }
        val report = loader().load()
        val tooMany = report.rejected.filter { r -> r.problems.any { it.message.contains("more than") } }
        assertThat(tooMany.map { it.file }).containsExactly("devices/p129.json", "devices/p130.json").inOrder()
        assertThat(source.reads).doesNotContain("devices/p129.json")
    }

    @Test
    fun aFileListedTwiceIsRejectedBothTimes() {
        source.addMap(signer)
        addSigned("test-phone")
        addSigned("other")
        source.devicesListing = listOf("test-phone.json", "other.json", "test-phone.json")
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("other")
        val duplicates = report.rejected.filter { it.file == "devices/test-phone.json" }
        assertThat(duplicates).hasSize(2)
        duplicates.forEach { assertThat(it.problems).isNotEmpty() }
    }

    @Test
    fun theResultDoesNotDependOnTheListingOrder() {
        source.addMap(signer)
        listOf("charlie", "alpha", "bravo").forEach { addSigned(it) }
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("alpha", "bravo", "charlie").inOrder()
    }
}
