package dev.nightjar.mast.quality.static.bridgeexec

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import org.junit.Test

/**
 * The bridge never starts a process outside the typed command runner crate, and clippy enforces
 * the same rule at compile time. This test reads the real `bridge/` tree.
 */
class BridgeNoExecCheckTest {

    private val bridge: File = BridgeTree.bridgeDir()

    @Test
    fun theRunnerCrateExists() {
        assertWithMessage("the typed command runner crate is missing")
            .that(File(bridge, BridgeExecScan.EXEC_CRATE + "Cargo.toml").isFile)
            .isTrue()
    }

    @Test
    fun noRustFileOutsideTheRunnerCrateStartsAProcess() {
        val files = BridgeTree.rustFiles(bridge)
        assertWithMessage("no Rust files found under $bridge").that(files).isNotEmpty()
        val findings = files.flatMap { BridgeExecScan.execUses(it, File(bridge, it).readText()) }
        assertWithMessage("process start-up outside ${BridgeExecScan.EXEC_CRATE}:\n" + findings.joinToString("\n"))
            .that(findings)
            .isEmpty()
    }

    @Test
    fun onlyTheRunnerCrateSwitchesOffTheExecBan() {
        val findings = BridgeTree.rustFiles(bridge)
            .flatMap { BridgeExecScan.badAllows(it, File(bridge, it).readText()) }
        assertWithMessage("allows of clippy::disallowed_methods out of scope:\n" + findings.joinToString("\n"))
            .that(findings)
            .isEmpty()
    }

    @Test
    fun theListedNonExecAllowsStillExist() {
        // A stale entry would silently pre-approve a future file at that path.
        val stale = BridgeExecScan.NON_EXEC_ALLOWS.keys.filterNot { File(bridge, it).isFile }
        assertWithMessage("remove these entries from NON_EXEC_ALLOWS").that(stale).isEmpty()
    }

    @Test
    fun clippyBansEveryProcessStartUpCall() {
        val clippy = File(bridge, "clippy.toml")
        assertWithMessage("bridge/clippy.toml is missing").that(clippy.isFile).isTrue()
        assertWithMessage("bridge/clippy.toml must ban these in disallowed-methods")
            .that(BridgeExecScan.missingClippyBans(clippy.readText()))
            .isEmpty()
    }

    @Test
    fun theWorkspaceDeniesTheBannedMethods() {
        assertWithMessage("[workspace.lints.clippy] must set disallowed_methods = \"deny\"")
            .that(BridgeExecScan.workspaceDeniesDisallowedMethods(File(bridge, "Cargo.toml").readText()))
            .isTrue()
    }

    @Test
    fun everyMemberCrateTakesTheWorkspaceLints() {
        val manifests = BridgeTree.memberManifests(bridge)
        assertThat(manifests).isNotEmpty()
        val missing = manifests.filterNot { BridgeExecScan.crateInheritsWorkspaceLints(File(bridge, it).readText()) }
        assertWithMessage("these crates need [lints] workspace = true, or the clippy bans do not apply")
            .that(missing)
            .isEmpty()
    }
}
