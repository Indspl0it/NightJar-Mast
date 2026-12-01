package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.bridge.module.BridgeModuleResult
import dev.nightjar.mast.bridge.module.BundledModuleAssets
import dev.nightjar.mast.bridge.module.ModuleBridge
import dev.nightjar.mast.bridge.module.ModuleFiles
import dev.nightjar.mast.bridge.module.ModuleFolders
import dev.nightjar.mast.bridge.module.ModuleVersion
import dev.nightjar.mast.bridge.module.ShellModuleBridge
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.onboarding.check.module.ModuleInstallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppBootModuleInstallerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class FakeFiles : ModuleFiles {
        var folders: ModuleFolders? = ModuleFolders(active = null, pending = null, removeMarked = false, disabled = false)
        var stageReason: String? = null
        var throwOnRead: RuntimeException? = null
        val staged = mutableListOf<String>()
        var cleared = 0

        override fun stage(zip: File, sha256: String): String? {
            staged += sha256
            return stageReason
        }

        override fun clearStaging(): Boolean {
            cleared++
            return true
        }

        override fun readFolders(): ModuleFolders? {
            throwOnRead?.let { throw it }
            return folders
        }
    }

    private class FakeBridge : ModuleBridge {
        var answer: BridgeModuleResult = BridgeModuleResult.Done
        val installs = mutableListOf<String>()

        override fun install(sha256: String): BridgeModuleResult {
            installs += sha256
            return answer
        }

        override fun remove(): BridgeModuleResult = BridgeModuleResult.Done
    }

    private val files = FakeFiles()
    private val bridge = FakeBridge()
    private var offers = 0
    private var offerFails = false

    private val zip: ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            out.putNextEntry(ZipEntry("module.prop"))
            out.write("id=nightjar_mast\nversion=0.2.0\nversionCode=2\n".toByteArray())
            out.closeEntry()
        }
    }.toByteArray()

    private val sha: String = MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }

    private fun assets(zipBytes: ByteArray? = zip, sidecar: String? = "$sha  nightjar-mast.zip\n"): (String) -> InputStream? = { path ->
        when (path) {
            BundledModuleAssets.ZIP_ASSET -> zipBytes?.let { ByteArrayInputStream(it) }
            BundledModuleAssets.SHA_ASSET -> sidecar?.let { ByteArrayInputStream(it.toByteArray()) }
            else -> null
        }
    }

    private fun installer(open: (String) -> InputStream? = assets()) = AppBootModuleInstaller(
        load = { BundledModuleAssets.load(open) },
        files = files,
        bridge = bridge,
        workDir = { folder.root },
        describe = { kind, detail -> if (detail == null) kind.name else "${kind.name}: $detail" },
        offerReboot = {
            offers++
            if (offerFails) throw IllegalStateException("notifications off")
        },
        io = Dispatchers.Unconfined,
    )

    @Test
    fun aGoodInstallNeedsARestartAndOffersIt() = runTest {
        val result = installer().install()

        assertEquals(ModuleInstallResult.Installed(restartNeeded = true), result)
        assertEquals(listOf(sha), files.staged)
        assertEquals(listOf(sha), bridge.installs)
        assertEquals(1, offers)
        assertTrue(files.cleared >= 1, "The staged zip is removed after the install.")
    }

    @Test
    fun aFailedOfferNeverFailsTheInstall() = runTest {
        offerFails = true
        assertEquals(ModuleInstallResult.Installed(restartNeeded = true), installer().install())
    }

    @Test
    fun aMissingOrDamagedModuleFileInstallsNothing() = runTest {
        assertEquals(ModuleInstallResult.Failed("PACKAGE"), installer(assets(zipBytes = null)).install())
        assertEquals(ModuleInstallResult.Failed("PACKAGE"), installer(assets(sidecar = null)).install())
        assertEquals(ModuleInstallResult.Failed("PACKAGE"), installer(assets(sidecar = "not a hash")).install())
        assertEquals(ModuleInstallResult.Failed("PACKAGE"), installer(assets(sidecar = "0".repeat(64))).install())
        assertTrue(files.staged.isEmpty())
        assertTrue(bridge.installs.isEmpty())
        assertEquals(0, offers)
    }

    @Test
    fun rootAndManagerFailuresGiveTheirReasons() = runTest {
        files.stageReason = "copy failed"
        assertEquals(ModuleInstallResult.Failed("ROOT"), installer().install())

        files.stageReason = null
        bridge.answer = BridgeModuleResult.Unavailable
        assertEquals(ModuleInstallResult.Failed("ROOT"), installer().install())

        bridge.answer = BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER)
        assertEquals(ModuleInstallResult.Failed("NO_MANAGER"), installer().install())

        bridge.answer = BridgeModuleResult.Refused(ShellModuleBridge.CODE_HASH_MISMATCH)
        assertEquals(ModuleInstallResult.Failed("PROVIDER: staged_hash_mismatch"), installer().install())

        bridge.answer = BridgeModuleResult.Failed("! Unzip error")
        assertEquals(ModuleInstallResult.Failed("PROVIDER: ! Unzip error"), installer().install())

        bridge.answer = BridgeModuleResult.Failed("   ")
        assertEquals(ModuleInstallResult.Failed("PROVIDER"), installer().install())
        assertEquals(0, offers)
    }

    @Test
    fun anInstalledCurrentModuleNeedsNoRestartButAPendingOneOffersIt() = runTest {
        files.folders = ModuleFolders(active = ModuleVersion(2, "0.2.0"), pending = null, removeMarked = false, disabled = false)
        assertEquals(ModuleInstallResult.Installed(restartNeeded = false), installer().install())
        assertEquals(0, offers)

        files.folders = ModuleFolders(active = null, pending = ModuleVersion(2, "0.2.0"), removeMarked = false, disabled = false)
        assertEquals(ModuleInstallResult.Installed(restartNeeded = true), installer().install())
        assertEquals(1, offers)
        assertTrue(bridge.installs.isEmpty(), "A current module is not installed again.")
    }

    @Test
    fun anUnexpectedFaultIsAFailureAndCancellationIsThrown() = runTest {
        files.throwOnRead = IllegalStateException("shell gone")
        assertEquals(ModuleInstallResult.Failed("UNEXPECTED"), installer().install())

        files.throwOnRead = CancellationException("stop")
        assertFailsWith<CancellationException> { installer().install() }
    }

    @Test
    fun loggableDetailKeepsACodeAndHidesFreeText() {
        assertEquals("none", ModuleInstallReasons.loggable(null))
        assertEquals("none", ModuleInstallReasons.loggable("  "))
        assertEquals("did_not_run", ModuleInstallReasons.loggable("did_not_run"))
        assertEquals("free text of 13 characters", ModuleInstallReasons.loggable("! Unzip error"))
    }

    @Test
    fun everyFailureWritesOneLogLineWithoutFreeText() = runTest {
        val lines = mutableListOf<String>()
        val previous = NjLog.sink
        NjLog.sink = NjLog.Sink { _, _, message -> lines += message }
        try {
            bridge.answer = BridgeModuleResult.Failed("! secret path /data/adb/x")
            installer().install()
        } finally {
            NjLog.sink = previous
        }
        assertEquals(1, lines.count { it.startsWith("Boot module install did not complete: kind=PROVIDER") })
        assertTrue(lines.none { it.contains("secret") || it.contains("/data") })
    }
}
