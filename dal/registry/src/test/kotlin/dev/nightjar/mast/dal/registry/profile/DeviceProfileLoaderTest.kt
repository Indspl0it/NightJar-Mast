package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The loader keeps only valid profiles and F3 maps that the real linter accepts. A bad file is
 * left out as if absent and its problems are reported for the Health screen.
 */
class DeviceProfileLoaderTest {

    private val source = FakeAssetSource()
    private val linting = TestLinting()

    private fun loader(linter: TestLinting = linting) = DeviceProfileLoader(source, linter.linter)

    /** Each id gets its own model, so two fixture profiles never overlap. */
    private fun json(id: String): String = ProfileFixtures.profileJson(id = id, models = listOf("model-$id"))

    private fun addProfile(id: String, bytes: ByteArray = json(id).toByteArray()) =
        source.addProfile("$id.json", bytes)

    private fun messagesOf(report: ProfileLoadReport, file: String): List<String> =
        report.rejected.single { it.file == file }.problems.map { it.message }

    private companion object {
        const val MAP_FILE = "f3maps/test-modem-1.0.json"
    }

    @Test
    fun aValidProfileWithItsMapIsAccepted() {
        source.addMap()
        addProfile("test-phone")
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
        addProfile("test-phone")
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(report.rejected.single().problems.map { it.pointer }).contains("/qdb/f3_map")
    }

    @Test
    fun aMapThatFailsTheLinterIsRejectedAndShownOnHealth() {
        val badMap = ProfileFixtures.mapJson().replace("RegistrationState", "NoSuchBody")
        source.addMap(badMap.toByteArray())
        addProfile("test-phone")
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        assertThat(report.rejected.map { it.file }).containsExactly("devices/test-phone.json", MAP_FILE).inOrder()
        assertThat(report.rejected.last().problems).isNotEmpty()
    }

    @Test
    fun onlyJsonFilesInTheTwoFoldersAreRead() {
        source.addMap()
        addProfile("test-phone")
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
    fun malformedJsonIsRejectedWithoutACrash() {
        source.addMap()
        addProfile("broken", "{ \"profile\": ".toByteArray())
        addProfile("binary", byteArrayOf(0xFF.toByte(), 0x00, 0x7F))
        addProfile("test-phone")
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
        source.addMap()
        source.addProfile("other-name.json", json("test-phone").toByteArray())
        val report = loader().load()
        assertThat(report.rejected.single().problems.map { it.pointer }).contains("/profile")
        assertThat(report.accepted).isEmpty()
    }

    @Test
    fun aProfileThatFailsTheLinterIsNotUsedAndItsMessageIsKept() {
        source.addMap()
        val lintFails = ProfileFixtures.profileJson(
            id = "lint-fails",
            models = listOf("model-lint-fails"),
            f3Map = ProfileFixtures.MISSING_F3_MAP,
        )
        addProfile("lint-fails", lintFails.toByteArray())
        addProfile("test-phone")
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
        source.addMap()
        addProfile("first", ProfileFixtures.profileJson(id = "first").toByteArray())
        addProfile("second", ProfileFixtures.profileJson(id = "second").toByteArray())
        val report = loader().load()
        assertThat(report.accepted).isEmpty()
        report.rejected.forEach { rejected ->
            assertThat(rejected.problems.map { it.pointer }).contains("/match")
        }
        assertThat(report.rejected).hasSize(2)
    }

    @Test
    fun aLinterCrashRejectsEveryLintedFileNotTheApp() {
        source.addMap()
        addProfile("test-phone")
        val report = loader(linter = TestLinting(crash = true)).load()
        assertThat(report.accepted).isEmpty()
        assertThat(messagesOf(report, "devices/test-phone.json").single()).contains("IllegalStateException")
        assertThat(messagesOf(report, MAP_FILE).single()).contains("IllegalStateException")
    }

    @Test
    fun readFailuresRejectOnlyTheAffectedFile() {
        source.addMap()
        addProfile("io-fails")
        addProfile("throws")
        addProfile("test-phone")
        source.failing += "devices/io-fails.json"
        source.throwing += "devices/throws.json"
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("test-phone")
        assertThat(messagesOf(report, "devices/io-fails.json").single()).contains("could not be read")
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
        source.addMap()
        addProfile("test-phone")
        addProfile("other")
        source.devicesListing = listOf("test-phone.json", "other.json", "test-phone.json")
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("other")
        val duplicates = report.rejected.filter { it.file == "devices/test-phone.json" }
        assertThat(duplicates).hasSize(2)
        duplicates.forEach { assertThat(it.problems).isNotEmpty() }
    }

    @Test
    fun theResultDoesNotDependOnTheListingOrder() {
        source.addMap()
        listOf("charlie", "alpha", "bravo").forEach { addProfile(it) }
        val report = loader().load()
        assertThat(report.accepted.map { it.profile.profile }).containsExactly("alpha", "bravo", "charlie").inOrder()
    }
}
