package dev.nightjar.mast.quality.static.bridgeexec

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Seeded inputs for the no-exec rules. Each seeded violation must fail the check. */
class BridgeExecScanTest {

    private val outside = "crates/nj-ipc/src/server.rs"
    private val inside = "crates/nj-exec/src/system.rs"

    @Test
    fun seededCommandNewOutsideTheRunnerCrateFails() {
        val src = "fn run() {\n    let c = std::process::Command::new(\"/system/bin/sh\");\n}\n"
        val findings = BridgeExecScan.execUses(outside, src)
        assertThat(findings).hasSize(1)
        assertThat(findings.single().line).isEqualTo(2)
        assertThat(findings.single().path).isEqualTo(outside)
    }

    @Test
    fun commandNewAfterAnImportFails() {
        val src = "use std::process::{Command, Stdio};\nfn f() { Command::new(\"x\"); }\n"
        val lines = BridgeExecScan.execUses(outside, src).map { it.line }
        assertThat(lines).containsExactly(1, 2).inOrder()
    }

    @Test
    fun commandInsideTheRunnerCratePasses() {
        val src = "use std::process::Command;\nfn f() { Command::new(\"/system/bin/setprop\"); }\n"
        assertThat(BridgeExecScan.execUses(inside, src)).isEmpty()
        assertThat(BridgeExecScan.execUses("crates\\nj-exec\\tests\\t.rs", src)).isEmpty()
    }

    @Test
    fun aCrateWhoseNameStartsLikeTheRunnerIsStillOutside() {
        val src = "fn f() { std::process::Command::new(\"x\"); }"
        assertThat(BridgeExecScan.execUses("crates/nj-exec-extra/src/lib.rs", src)).hasSize(1)
    }

    @Test
    fun libcExecSystemForkAndSpawnFail() {
        for (call in listOf("execve", "execvp", "execl", "fexecve", "system", "fork", "vfork", "posix_spawnp")) {
            val src = "unsafe fn f() { libc::$call(p, a, e); }"
            assertThat(BridgeExecScan.execUses(outside, src)).hasSize(1)
        }
    }

    @Test
    fun importedLibcAndNixFormsFail() {
        val seeds = listOf(
            "use libc::{c_int, fork};",
            "use libc::*;",
            "use nix::unistd::execv;",
            "use nix::unistd::{getpid, fork};",
            "use nix::unistd::*;",
            "fn f() { ::nix::unistd::fork(); }",
            "fn f() { libc::syscall(libc::SYS_execve, a, b, c); }",
            "use std::{process::{Command}};",
        )
        for (seed in seeds) {
            assertThat(BridgeExecScan.execUses(outside, seed)).isNotEmpty()
        }
    }

    @Test
    fun harmlessNamesDoNotFail() {
        val src = """
            use libc::{c_int, read, close};
            use crate::cli::Command;
            fn f(c: Command) -> CommandExt { libc::getpid(); systematic(); forked_count() }
            let w = Command::Daemon { stop_on_stdin_eof: false };
        """.trimIndent()
        assertThat(BridgeExecScan.execUses(outside, src)).isEmpty()
    }

    @Test
    fun banWordsInCommentsAndStringsDoNotFail() {
        val src = """
            /// Never call std::process::Command::new here.
            // libc::fork() is banned.
            /* outer /* nested libc::execve */ still a comment Command::new */
            const BANNED: &[&str] = &["process::Command", "Command::new", "libc::exec"];
            const RAW: &str = r#"libc::system("sh") "quoted" "#;
            const BYTES: &[u8] = b"libc::fork";
            const RAW_BYTES: &[u8] = br##"Command::new "# still inside"##;
            const QUOTE: char = '"';
            const ESC: char = '\'';
            fn f<'a>(x: &'a str) -> &'a str { x }
        """.trimIndent()
        assertThat(BridgeExecScan.execUses(outside, src)).isEmpty()
    }

    @Test
    fun codeAfterLiteralsIsStillScanned() {
        val src = "const Q: char = '\"';\nconst S: &str = \"a \\\" b\";\nfn f() { libc::fork(); }\n"
        val findings = BridgeExecScan.execUses(outside, src)
        assertThat(findings.map { it.line }).containsExactly(3)
    }

    @Test
    fun anUnterminatedCommentHidesTheRestButStaysSafe() {
        // The file does not compile, so clippy fails it anyway. The scan must not crash.
        assertThat(BridgeExecScan.execUses(outside, "fn f() {} /* open libc::fork()")).isEmpty()
        assertThat(BridgeExecScan.execUses(outside, "")).isEmpty()
    }

    @Test
    fun lineNumbersSurviveBlankedMultiLineLiterals() {
        val src = "const A: &str = \"line one\nline two\";\n/* a\nb */\nfn f() { libc::system(c); }\n"
        assertThat(BridgeExecScan.execUses(outside, src).single().line).isEqualTo(5)
    }

    @Test
    fun allowOfTheBanOutsideTheRunnerCrateFails() {
        val src = "#[allow(clippy::disallowed_methods)]\nfn f() {}\n"
        assertThat(BridgeExecScan.badAllows(outside, src).single().line).isEqualTo(1)
        val expect = "#[expect(\n    clippy::disallowed_methods,\n    reason = \"x\"\n)]\nfn f() {}\n"
        assertThat(BridgeExecScan.badAllows(outside, expect)).hasSize(1)
        assertThat(BridgeExecScan.badAllows(outside, "#![allow(clippy::all, clippy::disallowed_methods)]")).hasSize(1)
    }

    @Test
    fun scopedAllowInsideTheRunnerCratePassesButCrateWideFails() {
        val scoped = "#[allow(clippy::disallowed_methods, reason = \"fixed command\")]\nlet c = Command::new(p);"
        assertThat(BridgeExecScan.badAllows(inside, scoped)).isEmpty()
        val crateWide = "#![allow(clippy::disallowed_methods)]\n"
        assertThat(BridgeExecScan.badAllows("crates/nj-exec/src/lib.rs", crateWide)).hasSize(1)
    }

    @Test
    fun listedNonExecAllowsPassAndOtherLintsDoNotCount() {
        val src = "#![allow(clippy::disallowed_types, clippy::disallowed_methods)]\n"
        assertThat(BridgeExecScan.badAllows("crates/nj-proto/src/lib.rs", src)).isEmpty()
        assertThat(BridgeExecScan.badAllows(outside, "#[allow(clippy::disallowed_types)]\nfn f() {}")).isEmpty()
        assertThat(BridgeExecScan.badAllows(outside, "// #[allow(clippy::disallowed_methods)]\n")).isEmpty()
    }

    @Test
    fun aListedNonExecAllowDoesNotExcuseAnExecUse() {
        val src = "#![allow(clippy::disallowed_methods)]\nfn f() { std::process::Command::new(\"x\"); }"
        assertThat(BridgeExecScan.execUses("crates/nj-proto/src/lib.rs", src)).hasSize(1)
    }

    @Test
    fun clippyConfigMissingABanFails() {
        val full = clippyToml(BridgeExecScan.REQUIRED_DISALLOWED_METHODS)
        assertThat(BridgeExecScan.missingClippyBans(full)).isEmpty()
        val withoutFork = clippyToml(BridgeExecScan.REQUIRED_DISALLOWED_METHODS - "libc::fork")
        assertThat(BridgeExecScan.missingClippyBans(withoutFork)).containsExactly("libc::fork")
    }

    @Test
    fun commentedOutBansAndOtherArraysDoNotCount() {
        val toml = """
            disallowed-types = [
                { path = "std::process::Command::new", reason = "wrong list" },
            ]
            disallowed-methods = [
                # { path = "libc::system", reason = "commented out" },
                { path = "std::process::Command::new", reason = "only nj-exec # runs commands" },
            ]
        """.trimIndent()
        assertThat(BridgeExecScan.disallowedMethodPaths(toml)).containsExactly("std::process::Command::new")
        assertThat(BridgeExecScan.disallowedMethodPaths("")).isEmpty()
        assertThat(BridgeExecScan.disallowedMethodPaths("disallowed-methods = [\n { path = \"a\" },\n")).isEmpty()
    }

    @Test
    fun workspaceLintLevelMustDeny() {
        val deny = "[workspace.lints.clippy]\nunwrap_used = \"deny\"\ndisallowed_methods = \"deny\"\n[profile.release]\n"
        assertThat(BridgeExecScan.workspaceDeniesDisallowedMethods(deny)).isTrue()
        val warn = deny.replace("disallowed_methods = \"deny\"", "disallowed_methods = \"warn\"")
        assertThat(BridgeExecScan.workspaceDeniesDisallowedMethods(warn)).isFalse()
        val otherSection = "[workspace.lints.rust]\ndisallowed_methods = \"deny\"\n"
        assertThat(BridgeExecScan.workspaceDeniesDisallowedMethods(otherSection)).isFalse()
        val commented = "[workspace.lints.clippy]\n# disallowed_methods = \"deny\"\n"
        assertThat(BridgeExecScan.workspaceDeniesDisallowedMethods(commented)).isFalse()
    }

    @Test
    fun crateMustTakeTheWorkspaceLints() {
        val inherits = "[package]\nname = \"a\"\n\n[lints]\nworkspace = true\n"
        assertThat(BridgeExecScan.crateInheritsWorkspaceLints(inherits)).isTrue()
        assertThat(BridgeExecScan.crateInheritsWorkspaceLints("[package]\nname = \"a\"\n")).isFalse()
        assertThat(BridgeExecScan.crateInheritsWorkspaceLints("[lints]\n[dependencies]\nworkspace = true\n"))
            .isFalse()
    }

    private fun clippyToml(paths: List<String>): String =
        "msrv = \"1.99\"\n\ndisallowed-methods = [\n" +
            paths.joinToString("") { "    { path = \"$it\", reason = \"only nj-exec runs fixed commands\" },\n" } +
            "]\n"
}
