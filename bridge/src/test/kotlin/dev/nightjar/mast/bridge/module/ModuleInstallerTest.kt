package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test

class ModuleInstallerTest {

    /** Root file steps in memory. It never runs a process. */
    private class FakeFiles : ModuleFiles {
        var folders: ModuleFolders? = ModuleFolders(null, null, removeMarked = false, disabled = false)
        var stageError: String? = null
        var staged: Pair<ByteArray, String>? = null
        var clears = 0

        override fun stage(zip: File, sha256: String): String? {
            stageError?.let { return it }
            staged = zip.readBytes() to sha256
            return null
        }

        override fun clearStaging(): Boolean {
            clears++
            staged = null
            return true
        }

        override fun readFolders(): ModuleFolders? = folders
    }

    /** A bridge that answers from a fixed result and records the hashes it gets. */
    private class FakeBridge : ModuleBridge {
        var installAnswer: BridgeModuleResult = BridgeModuleResult.Done
        var removeAnswer: BridgeModuleResult = BridgeModuleResult.Done
        val installs = mutableListOf<String>()
        var removes = 0

        override fun install(sha256: String): BridgeModuleResult {
            installs += sha256
            return installAnswer
        }

        override fun remove(): BridgeModuleResult {
            removes++
            return removeAnswer
        }
    }

    private val zipBytes = "module zip".toByteArray()
    private lateinit var workDir: File
    private lateinit var sha: String
    private val files = FakeFiles()
    private val bridge = FakeBridge()

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("module").toFile()
        val probe = File(workDir, "probe.bin").apply { writeBytes(zipBytes) }
        sha = BridgeLauncher.sha256(probe)
        probe.delete()
    }

    private fun installer(
        versionCode: Long = 20,
        hash: String = sha,
        open: () -> java.io.InputStream = { ByteArrayInputStream(zipBytes) },
    ) = ModuleInstaller(BundledModule(hash, versionCode, "2.0", open), files, bridge, workDir)

    private fun folders(
        active: ModuleVersion? = null,
        pending: ModuleVersion? = null,
        remove: Boolean = false,
        disabled: Boolean = false,
    ) = ModuleFolders(active, pending, remove, disabled)

    @Test
    fun installStagesTheCheckedZipAndAsksTheBridgeWithTheBuildHash() {
        val result = installer().install()

        assertEquals(InstallResult.RestartToFinish(ModuleVersion(20, "2.0")), result)
        assertEquals(listOf(sha), bridge.installs)
        assertEquals(1, files.clears)
        assertTrue(workDir.listFiles().orEmpty().isEmpty(), "the local copy is removed")
    }

    @Test
    fun theStagedCopyIsTheBundledZipWithItsHash() {
        var stagedSeen: Pair<ByteArray, String>? = null
        val recording = object : ModuleBridge by bridge {
            override fun install(sha256: String): BridgeModuleResult {
                stagedSeen = files.staged
                return bridge.install(sha256)
            }
        }
        ModuleInstaller(BundledModule(sha, 20, "2.0", { ByteArrayInputStream(zipBytes) }), files, recording, workDir)
            .install()

        val staged = stagedSeen
        assertTrue(staged != null && staged.first.contentEquals(zipBytes) && staged.second == sha)
    }

    @Test
    fun aZipThatDoesNotMatchItsBuildHashIsNeverStaged() {
        val result = installer(hash = "0".repeat(64)).install()

        assertEquals(InstallResult.PackagedHashMismatch, result)
        assertEquals(null, files.staged)
        assertTrue(bridge.installs.isEmpty())
        assertTrue(workDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun anEmptyBuildHashMeansNoModuleInThisBuild() {
        val result = installer(hash = "").install()

        assertEquals(InstallResult.PackagedHashMismatch, result)
        assertTrue(bridge.installs.isEmpty())
    }

    @Test
    fun anUnreadableAssetIsNeverStaged() {
        val result = installer(open = { throw IOException("no asset") }).install()

        assertEquals(InstallResult.PackagedHashMismatch, result)
        assertTrue(bridge.installs.isEmpty())
    }

    @Test
    fun aStagingFailureStopsBeforeTheBridgeAndCleansUp() {
        files.stageError = "copy failed"

        val result = installer().install()

        assertEquals(InstallResult.StagingFailed("copy failed"), result)
        assertTrue(bridge.installs.isEmpty())
        assertEquals(1, files.clears)
        assertTrue(workDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aProviderFailureShowsItsOutputAndLeavesNothingStaged() {
        bridge.installAnswer = BridgeModuleResult.Failed("! Unzip error\u0007\nInstallation failed")

        val result = installer().install()

        assertEquals(InstallResult.ProviderFailed("! Unzip error\nInstallation failed"), result)
        assertEquals(null, files.staged)
        assertEquals(1, files.clears)
    }

    @Test
    fun longProviderOutputKeepsItsEnd() {
        bridge.installAnswer = BridgeModuleResult.Failed("x".repeat(10_000) + "the end")

        val result = installer().install()

        val output = assertIs<InstallResult.ProviderFailed>(result).output
        assertEquals(4_000, output.length)
        assertTrue(output.endsWith("the end"))
    }

    @Test
    fun aBridgeRefusalIsReportedAndCleansUp() {
        bridge.installAnswer = BridgeModuleResult.Refused("bridge_binary_mismatch")

        val result = installer().install()

        assertEquals(InstallResult.Refused("bridge_binary_mismatch"), result)
        assertEquals(1, files.clears)
    }

    @Test
    fun aSilentBridgeIsReportedAndCleansUp() {
        bridge.installAnswer = BridgeModuleResult.Unavailable

        assertEquals(InstallResult.BridgeUnavailable, installer().install())
        assertEquals(1, files.clears)
    }

    @Test
    fun anOlderInstalledModuleOffersUpdateAndTheSamePathRuns() {
        files.folders = folders(active = ModuleVersion(10, "1.0"))
        val installer = installer(versionCode = 20)

        assertEquals(ModuleState.Active(ModuleVersion(10, "1.0"), updateAvailable = true), installer.state())
        assertEquals(InstallResult.RestartToFinish(ModuleVersion(20, "2.0")), installer.install())
        assertEquals(listOf(sha), bridge.installs)
    }

    @Test
    fun aCurrentModuleIsNotInstalledAgain() {
        files.folders = folders(active = ModuleVersion(20, "2.0"))
        val installer = installer(versionCode = 20)

        assertEquals(ModuleState.Active(ModuleVersion(20, "2.0"), updateAvailable = false), installer.state())
        assertEquals(InstallResult.AlreadyCurrent, installer.install())
        assertTrue(bridge.installs.isEmpty())
    }

    private fun installerWithContent(contentId: String?) = ModuleInstaller(
        BundledModule(sha, 20, "2.0", { ByteArrayInputStream(zipBytes) }, contentId),
        files,
        bridge,
        workDir,
    )

    @Test
    fun aModuleWithTheSameVersionCodeButOtherContentIsUpdated() {
        val oldId = "a".repeat(64)
        val newId = "b".repeat(64)
        files.folders = folders(active = ModuleVersion(20, "2.0", oldId))
        val installer = installerWithContent(newId)

        assertEquals(
            ModuleState.Active(ModuleVersion(20, "2.0", oldId), updateAvailable = true),
            installer.state(),
        )
        assertEquals(
            InstallResult.RestartToFinish(ModuleVersion(20, "2.0", newId)),
            installer.install(),
        )
        assertEquals(listOf(sha), bridge.installs)
    }

    @Test
    fun aModuleFromBeforeContentIdsIsUpdatedToABuildThatHasOne() {
        files.folders = folders(active = ModuleVersion(20, "2.0", null))

        assertEquals(
            InstallResult.RestartToFinish(ModuleVersion(20, "2.0", "c".repeat(64))),
            installerWithContent("c".repeat(64)).install(),
        )
    }

    @Test
    fun aModuleWithTheSameContentIdIsNotInstalledAgain() {
        val id = "d".repeat(64)
        files.folders = folders(active = ModuleVersion(20, "2.0", id))

        assertEquals(InstallResult.AlreadyCurrent, installerWithContent(id).install())
        assertTrue(bridge.installs.isEmpty())
    }

    @Test
    fun aNewerInstalledModuleOffersNoUpdate() {
        files.folders = folders(active = ModuleVersion(30, "3.0"))

        assertEquals(ModuleState.Active(ModuleVersion(30, "3.0"), updateAvailable = false), installer().state())
    }

    @Test
    fun aPendingInstallShowsRestartToFinish() {
        files.folders = folders(active = ModuleVersion(10, "1.0"), pending = ModuleVersion(20, "2.0"))

        assertEquals(ModuleState.RestartToFinish(ModuleVersion(20, "2.0")), installer().state())
        assertEquals(InstallResult.AlreadyCurrent, installer().install())
    }

    @Test
    fun stateCoversEveryFolderCombination() {
        files.folders = folders()
        assertEquals(ModuleState.NotInstalled, installer().state())
        files.folders = folders(active = ModuleVersion(20, "2.0"), remove = true)
        assertEquals(ModuleState.RemovalPending, installer().state())
        files.folders = folders(active = ModuleVersion(20, "2.0"), disabled = true)
        assertEquals(ModuleState.Disabled(ModuleVersion(20, "2.0")), installer().state())
        files.folders = null
        assertEquals(ModuleState.Unknown, installer().state())
    }

    @Test
    fun reinstallAfterARemovalMarkRunsTheInstall() {
        files.folders = folders(active = ModuleVersion(20, "2.0"), remove = true)

        assertEquals(InstallResult.RestartToFinish(ModuleVersion(20, "2.0")), installer().install())
    }

    @Test
    fun removeMarksTheModuleForRemoval() {
        files.folders = folders(active = ModuleVersion(20, "2.0"))

        assertEquals(RemoveResult.RemovalPending, installer().remove())
        assertEquals(1, bridge.removes)
    }

    @Test
    fun removeWithoutAModuleDoesNothing() {
        assertEquals(RemoveResult.NotInstalled, installer().remove())
        assertEquals(0, bridge.removes)
    }

    @Test
    fun removeOfAMarkedModuleDoesNotAskAgain() {
        files.folders = folders(active = ModuleVersion(20, "2.0"), remove = true)

        assertEquals(RemoveResult.RemovalPending, installer().remove())
        assertEquals(0, bridge.removes)
    }

    @Test
    fun removeWithAnUnknownStateDoesNothing() {
        files.folders = null

        assertEquals(RemoveResult.BridgeUnavailable, installer().remove())
        assertEquals(0, bridge.removes)
    }

    @Test
    fun removeFailuresAreReported() {
        files.folders = folders(active = ModuleVersion(20, "2.0"))
        bridge.removeAnswer = BridgeModuleResult.Failed("ksud: not found")
        assertEquals(RemoveResult.ProviderFailed("ksud: not found"), installer().remove())
        bridge.removeAnswer = BridgeModuleResult.Refused("emergency_call_active")
        assertEquals(RemoveResult.Refused("emergency_call_active"), installer().remove())
        bridge.removeAnswer = BridgeModuleResult.Unavailable
        assertEquals(RemoveResult.BridgeUnavailable, installer().remove())
        assertFalse(bridge.removes == 0)
    }
}
