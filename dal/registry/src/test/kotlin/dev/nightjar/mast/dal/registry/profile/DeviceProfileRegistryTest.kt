package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Selection end to end with the real linter: automatic match, generic fallback, a failing bundled
 * file, and the research-mode override with its import checks.
 */
class DeviceProfileRegistryTest {

    private val signer = TestSigner()
    private val source = FakeAssetSource().also { it.addMap(signer) }
    private val linting = TestLinting()
    private val store = FakeOverrideStore()
    private val phone = DeviceIdentity("TestMaker", "TM-1", "TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys")

    private fun registry(): DeviceProfileRegistry =
        DeviceProfileRegistry(DeviceProfileLoader(source, signer.verifier, linting.linter), linting.linter, store)

    private fun addSigned(id: String, json: String = ProfileFixtures.profileJson(id = id)) =
        source.addProfile("$id.json", json.toByteArray(), signer)

    private fun otherModel(): String = ProfileFixtures.profileJson(id = "other-model", models = listOf("TM-2"))

    private fun lintFailsJson(prefixes: List<String> = listOf("TestMaker/tm1/")): String = ProfileFixtures.profileJson(
        id = "lint-fails",
        prefixes = prefixes,
        f3Map = ProfileFixtures.MISSING_F3_MAP,
    )

    @Test
    fun theExactModelWithTheLongestPrefixIsSelected() {
        addSigned("broad", ProfileFixtures.profileJson(id = "broad", prefixes = listOf("TestMaker/")))
        addSigned("narrow", ProfileFixtures.profileJson(id = "narrow", prefixes = listOf("TestMaker/tm1/tm1:16/")))
        addSigned("other-model", otherModel())
        val selection = registry().select(phone, researchMode = false)
        assertThat(selection.profile?.profile?.profile).isEqualTo("narrow")
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.problems).isEmpty()
        assertThat(selection.overrideSaved).isFalse()
    }

    @Test
    fun noMatchLeavesTheGenericFallbackToTheCaller() {
        addSigned("other-model", otherModel())
        val selection = registry().select(phone, researchMode = false)
        assertThat(selection.profile).isNull()
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.NO_MATCH)
    }

    @Test
    fun aBundledFileThatFailsTheLinterIsSkippedAndShownOnHealth() {
        // The failing file is the better match; it must be ignored as if absent.
        addSigned("lint-fails", lintFailsJson(prefixes = listOf("TestMaker/tm1/tm1:16/")))
        addSigned("fallback-match", ProfileFixtures.profileJson(id = "fallback-match", prefixes = listOf("TestMaker/")))
        val selection = registry().select(phone, researchMode = false)
        assertThat(selection.profile?.profile?.profile).isEqualTo("fallback-match")
        assertThat(selection.problems.map { it.file }).containsExactly("devices/lint-fails.json")
    }

    @Test
    fun aFailingOnlyMatchGivesTheGenericFallbackWithTheMessage() {
        addSigned("lint-fails", lintFailsJson())
        val selection = registry().select(phone, researchMode = false)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.NO_MATCH)
        assertThat(selection.problems.single().message).contains(ProfileFixtures.MISSING_F3_MAP)
    }

    @Test
    fun aBundledOverrideAppliesInResearchModeOnly() {
        addSigned("test-phone")
        addSigned("other-model", otherModel())
        val registry = registry()

        val refused = registry.overrideWithBundled("other-model", researchMode = false)
        assertThat(refused).isInstanceOf(OverrideResult.Refused::class.java)
        assertThat(store.saved).isNull()

        val applied = registry.overrideWithBundled("other-model", researchMode = true)
        assertThat((applied as OverrideResult.Applied).profile.profile.profile).isEqualTo("other-model")
        assertThat(store.saved).isEqualTo(ProfileOverride.Bundled("other-model"))

        val on = registry.select(phone, researchMode = true)
        assertThat(on.profile?.profile?.profile).isEqualTo("other-model")
        assertThat(on.origin).isEqualTo(ProfileSelection.Origin.OVERRIDE_BUNDLED)
        assertThat(on.overrideSaved).isTrue()

        val off = registry.select(phone, researchMode = false)
        assertThat(off.profile?.profile?.profile).isEqualTo("test-phone")
        assertThat(off.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(off.overrideSaved).isTrue()
    }

    @Test
    fun anOverrideToAnUnknownOrRejectedProfileIsRefused() {
        addSigned("lint-fails", lintFailsJson())
        val registry = registry()
        val unknown = registry.overrideWithBundled("nothing-here", researchMode = true) as OverrideResult.Refused
        assertThat(unknown.problems.single().message).contains("No bundled profile")
        val rejected = registry.overrideWithBundled("lint-fails", researchMode = true) as OverrideResult.Refused
        assertThat(rejected.problems.single().pointer).isEqualTo("/qdb/f3_map")
        assertThat(store.saved).isNull()
    }

    @Test
    fun anImportThatPassesIsSavedAndUsed() {
        addSigned("test-phone")
        val registry = registry()
        val bytes = ProfileFixtures.importJson(id = "my-import", models = listOf("TM-9")).toByteArray()
        val result = registry.overrideWithImport(bytes, researchMode = true)
        assertThat((result as OverrideResult.Applied).profile.file).isEqualTo(DeviceProfileRegistry.IMPORTED_LABEL)
        assertThat(store.saved).isEqualTo(ProfileOverride.Imported(bytes))

        val selection = registry.select(phone, researchMode = true)
        assertThat(selection.profile?.profile?.profile).isEqualTo("my-import")
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.OVERRIDE_IMPORTED)
    }

    @Test
    fun theSavedImportIsACopyOfTheCallerBytes() {
        val bytes = ProfileFixtures.importJson(id = "my-import").toByteArray()
        val result = registry().overrideWithImport(bytes, researchMode = true)
        assertThat(result).isInstanceOf(OverrideResult.Applied::class.java)
        bytes.fill(0)
        assertThat((store.saved as ProfileOverride.Imported).bytes).isNotEqualTo(bytes)
    }

    @Test
    fun anImportThatFailsTheLinterIsRefusedWithTheLinterMessages() {
        val json = ProfileFixtures.importJson(id = "lint-fails", f3Map = ProfileFixtures.MISSING_F3_MAP)
        val bytes = json.toByteArray()
        val result = registry().overrideWithImport(bytes, researchMode = true)
        val problems = (result as OverrideResult.Refused).problems
        val expected = "No F3 map has the id \"${ProfileFixtures.MISSING_F3_MAP}\"."
        assertThat(problems.single().message).isEqualTo(expected)
        assertThat(problems.single().file).isEqualTo(DeviceProfileRegistry.IMPORTED_LABEL)
        assertThat(problems.single().pointer).isEqualTo("/qdb/f3_map")
        assertThat(store.saved).isNull()
    }

    @Test
    fun anImportIsLintedTogetherWithTheBundledFiles() {
        addSigned("test-phone")
        val registry = registry()

        // Same id as the bundled profile.
        val sameId = ProfileFixtures.importJson(id = "test-phone", models = listOf("TM-9")).toByteArray()
        val duplicate = registry.overrideWithImport(sameId, researchMode = true) as OverrideResult.Refused
        assertThat(duplicate.problems.map { it.pointer }).contains("/profile")

        // An F3 map that is not bundled.
        val noMap = ProfileFixtures.importJson(id = "no-map", models = listOf("TM-9"))
            .replace("\"test-modem-1.0\"", "\"other-modem-2.0\"")
            .toByteArray()
        val missing = registry.overrideWithImport(noMap, researchMode = true) as OverrideResult.Refused
        assertThat(missing.problems.map { it.pointer }).contains("/qdb/f3_map")
        assertThat(store.saved).isNull()
    }

    @Test
    fun anImportWithTheSameMatchBlockAsTheBundledProfileIsAccepted() {
        addSigned("test-phone")
        val registry = registry()
        // The import selects this phone exactly as the bundled profile does: it is an explicit override.
        val bytes = ProfileFixtures.importJson(id = "my-import").toByteArray()
        val result = registry.overrideWithImport(bytes, researchMode = true)
        assertThat((result as OverrideResult.Applied).profile.profile.profile).isEqualTo("my-import")

        val selection = registry.select(phone, researchMode = true)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.OVERRIDE_IMPORTED)
        assertThat(selection.profile?.profile?.profile).isEqualTo("my-import")
        assertThat(selection.problems).isEmpty()

        // The bundled profile still matches when research mode is off.
        val off = registry.select(phone, researchMode = false)
        assertThat(off.profile?.profile?.profile).isEqualTo("test-phone")
    }

    @Test
    fun anOverlappingImportIsStillRefusedForOtherLinterErrors() {
        addSigned("test-phone")
        val json = ProfileFixtures.importJson(id = "my-import", f3Map = ProfileFixtures.MISSING_F3_MAP)
        val result = registry().overrideWithImport(json.toByteArray(), researchMode = true) as OverrideResult.Refused
        assertThat(result.problems.map { it.pointer }).containsExactly("/qdb/f3_map")
        assertThat(store.saved).isNull()
    }

    @Test
    fun aLinterCrashRejectsTheBundledFilesAndRefusesTheImport() {
        addSigned("test-phone")
        val crashing = TestLinting(crash = true)
        val loader = DeviceProfileLoader(source, signer.verifier, crashing.linter)
        val registry = DeviceProfileRegistry(loader, crashing.linter, store)
        val selection = registry.select(phone, researchMode = false)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.NO_MATCH)
        assertThat(selection.problems.map { it.message }.any { it.contains("IllegalStateException") }).isTrue()
        // The crashed scan left no usable F3 map, so the import cannot pass.
        val result = registry.overrideWithImport(ProfileFixtures.importJson().toByteArray(), researchMode = true)
        assertThat(result).isInstanceOf(OverrideResult.Refused::class.java)
        assertThat(store.saved).isNull()
    }

    @Test
    fun anImportThatAllowsModemWritesOrNamesBackupPartitionsIsRefused() {
        val registry = registry()
        val withWrites = ProfileFixtures.profileJson(id = "my-import", backupPartitions = "[]").toByteArray()
        val writes = registry.overrideWithImport(withWrites, researchMode = true) as OverrideResult.Refused
        assertThat(writes.problems.map { it.pointer }).containsExactly("/nv_allowlist")
        assertThat(writes.problems.single().message).contains("cannot allow modem setting writes")

        val withBackup = ProfileFixtures.profileJson(id = "my-import", nvAllowList = "[]").toByteArray()
        val backup = registry.overrideWithImport(withBackup, researchMode = true) as OverrideResult.Refused
        assertThat(backup.problems.map { it.pointer }).containsExactly("/backup_partitions")

        val both = registry.overrideWithImport(ProfileFixtures.profileBytes("my-import"), researchMode = true)
        assertThat((both as OverrideResult.Refused).problems.map { it.pointer })
            .containsExactly("/nv_allowlist", "/backup_partitions")
            .inOrder()
        assertThat(linting.contractCalls).isEqualTo(0)
        assertThat(store.saved).isNull()
    }

    @Test
    fun aSavedImportThatAllowsModemWritesIsNotApplied() {
        addSigned("test-phone")
        store.saved = ProfileOverride.Imported(ProfileFixtures.profileBytes("my-import"))
        val selection = registry().select(phone, researchMode = true)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.problems.map { it.pointer }).containsAtLeast("/nv_allowlist", "/backup_partitions")
    }

    @Test
    fun aSavedImportIsLintedAgainOnEveryRead() {
        addSigned("test-phone")
        // Valid alone, but no bundled F3 map has its id, so it cannot apply.
        val noMap = ProfileFixtures.importJson(id = "my-import", models = listOf("TM-9"))
            .replace("\"test-modem-1.0\"", "\"other-modem-2.0\"")
        store.saved = ProfileOverride.Imported(noMap.toByteArray())
        val selection = registry().select(phone, researchMode = true)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.problems.map { it.pointer }).contains("/qdb/f3_map")
    }

    @Test
    fun anInvalidOrOversizedImportIsRefused() {
        val registry = registry()
        val malformed = registry.overrideWithImport("{".toByteArray(), researchMode = true) as OverrideResult.Refused
        assertThat(malformed.problems).isNotEmpty()
        val big = ByteArray(DeviceProfileParser.MAX_PROFILE_BYTES + 1) { ' '.code.toByte() }
        val oversized = registry.overrideWithImport(big, researchMode = true) as OverrideResult.Refused
        assertThat(oversized.problems.single().message).contains("larger than")
        assertThat(linting.contractCalls).isEqualTo(0)
        assertThat(store.saved).isNull()
    }

    @Test
    fun anImportIsRefusedWhenResearchModeIsOff() {
        val result = registry().overrideWithImport(ProfileFixtures.importJson().toByteArray(), researchMode = false)
        assertThat((result as OverrideResult.Refused).problems.single().message).contains("Research mode is off")
        assertThat(linting.contractCalls).isEqualTo(0)
        assertThat(store.saved).isNull()
    }

    @Test
    fun aDamagedSavedImportIsIgnoredAndReported() {
        addSigned("test-phone")
        store.saved = ProfileOverride.Imported("{ damaged".toByteArray())
        val selection = registry().select(phone, researchMode = true)
        assertThat(selection.profile?.profile?.profile).isEqualTo("test-phone")
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.overrideSaved).isTrue()
        assertThat(selection.problems.map { it.file }).contains(DeviceProfileRegistry.IMPORTED_LABEL)
    }

    @Test
    fun aSavedBundledOverrideThatIsNoLongerAvailableIsReported() {
        addSigned("test-phone")
        store.saved = ProfileOverride.Bundled("removed-profile")
        val selection = registry().select(phone, researchMode = true)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.problems.single().file).isEqualTo(DeviceProfileRegistry.BUNDLED_LABEL)
    }

    @Test
    fun storeFailuresNeverCrashTheSelection() {
        addSigned("test-phone")
        val registry = registry()
        store.failLoad = true
        val selection = registry.select(phone, researchMode = true)
        assertThat(selection.origin).isEqualTo(ProfileSelection.Origin.MATCHED)
        assertThat(selection.problems.single().file).isEqualTo(DeviceProfileRegistry.STORE_LABEL)

        store.failSave = true
        val save = registry.overrideWithBundled("test-phone", researchMode = true) as OverrideResult.Refused
        assertThat(save.problems.single().message).contains("could not be saved")

        store.failClear = true
        assertThat(registry.clearOverride()).isFalse()
    }

    @Test
    fun clearingTheOverrideRestoresTheAutomaticMatch() {
        addSigned("test-phone")
        addSigned("other-model", otherModel())
        val registry = registry()
        registry.overrideWithBundled("other-model", researchMode = true)
        assertThat(registry.clearOverride()).isTrue()
        val selection = registry.select(phone, researchMode = true)
        assertThat(selection.profile?.profile?.profile).isEqualTo("test-phone")
        assertThat(selection.overrideSaved).isFalse()
    }

    @Test
    fun theBundledProfilesAreScannedOnceEvenWithConcurrentCallers() {
        addSigned("test-phone")
        val registry = registry()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..32).map { pool.submit<ProfileSelection> { registry.select(phone, researchMode = false) } }
            results.forEach {
                assertThat(it.get(10, TimeUnit.SECONDS).origin).isEqualTo(ProfileSelection.Origin.MATCHED)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(source.reads.count { it == "devices/test-phone.json" }).isEqualTo(1)
    }
}
