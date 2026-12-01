package dev.nightjar.mast.quality.static.fuzz

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Test

class FuzzTargetsTest {

    private val temp: File = Files.createTempDirectory("fuzz-targets").toFile()

    @After
    fun cleanUp() {
        temp.deleteRecursively()
    }

    private val list = """
        # comment
        diag_reply   nj-diag   required  DIAG frame parser

        hdlc_deframe nj-hdlc   planned   HDLC deframer
    """.trimIndent()

    @Test
    fun parsesRequiredAndPlannedLines() {
        val parsed = FuzzTargets.parseList(list)
        assertThat(parsed.problems).isEmpty()
        assertThat(parsed.targets.map { Triple(it.name, it.crate, it.state) }).containsExactly(
            Triple("diag_reply", "nj-diag", TargetState.REQUIRED),
            Triple("hdlc_deframe", "nj-hdlc", TargetState.PLANNED),
        ).inOrder()
        assertThat(parsed.targets[0].parser).isEqualTo("DIAG frame parser")
        assertThat(parsed.targets[0].line).isEqualTo(2)
    }

    @Test
    fun reportsBadLinesUnknownStatesAndDuplicates() {
        val parsed = FuzzTargets.parseList(
            """
            only_two nj-x
            Bad-Name nj-diag required parser
            good nj-diag sometimes parser
            good2 crate required parser
            dup nj-diag required one
            dup nj-diag required two
            """.trimIndent(),
        )
        assertThat(parsed.targets.map { it.name }).containsExactly("dup")
        assertThat(parsed.problems).hasSize(5)
        assertThat(parsed.problems.last()).contains("already listed on line 5")
    }

    @Test
    fun emptyListHasNoTargetsAndNoProblems() {
        val parsed = FuzzTargets.parseList("")
        assertThat(parsed.targets).isEmpty()
        assertThat(parsed.problems).isEmpty()
    }

    @Test
    fun binNamesReadsOnlyBinTables() {
        val toml = """
            [package]
            name = "nj-diag-fuzz"

            [dependencies.nj-diag]
            path = ".."

            [[bin]]
            name = "diag_reply"   # the reply path
            path = "fuzz_targets/diag_reply.rs"

            [[bin]]
            name = "mask_decode"
            path = "fuzz_targets/mask_decode.rs"
        """.trimIndent()
        assertThat(FuzzTargets.binNames(toml)).containsExactly("diag_reply", "mask_decode").inOrder()
        assertThat(FuzzTargets.binNames("")).isEmpty()
    }

    @Test
    fun aRemovedRequiredTargetFailsWithItsName() {
        val listed = FuzzTargets.parseList(list).targets
        val problems = FuzzTargets.compare(listed, emptyList())
        assertThat(problems).containsExactly("missing fuzz target diag_reply (DIAG frame parser) in nj-diag")
    }

    @Test
    fun matchingTreeHasNoProblems() {
        val listed = FuzzTargets.parseList(list).targets
        assertThat(FuzzTargets.compare(listed, listOf(BridgeTarget("diag_reply", "nj-diag")))).isEmpty()
    }

    @Test
    fun plannedTargetThatAppearsMustBecomeRequired() {
        val listed = FuzzTargets.parseList(list).targets
        val problems = FuzzTargets.compare(
            listed,
            listOf(BridgeTarget("diag_reply", "nj-diag"), BridgeTarget("hdlc_deframe", "nj-hdlc")),
        )
        assertThat(problems.single()).contains("hdlc_deframe exists now")
    }

    @Test
    fun unlistedBridgeTargetWrongCrateAndDuplicateNamesFail() {
        val listed = FuzzTargets.parseList(list).targets
        val problems = FuzzTargets.compare(
            listed,
            listOf(
                BridgeTarget("diag_reply", "nj-efs2"),
                BridgeTarget("extra", "nj-qmi"),
                BridgeTarget("extra", "nj-f3"),
            ),
        )
        assertThat(problems).hasSize(4)
        assertThat(problems.joinToString("\n")).contains("defined in more than one crate")
        assertThat(problems.joinToString("\n")).contains("diag_reply is in nj-efs2")
        assertThat(problems.joinToString("\n")).contains("extra in nj-qmi has no line")
    }

    @Test
    fun bridgeTargetsReadsEveryCrateFuzzManifest() {
        val fuzz = File(temp, "crates/nj-diag/fuzz").apply { mkdirs() }
        File(fuzz, "Cargo.toml").writeText("[[bin]]\nname = \"mask_decode\"\n[[bin]]\nname = \"diag_reply\"\n")
        File(temp, "crates/nj-core").mkdirs()
        assertThat(FuzzTargets.bridgeTargets(temp)).containsExactly(
            BridgeTarget("diag_reply", "nj-diag"),
            BridgeTarget("mask_decode", "nj-diag"),
        ).inOrder()
        assertThat(FuzzTargets.bridgeTargets(File(temp, "missing"))).isEmpty()
    }

    @Test
    fun openReproducersBlockAndHiddenFilesDoNot() {
        File(temp, "diag_reply/open").mkdirs()
        File(temp, "diag_reply/open/.gitkeep").writeText("")
        File(temp, "diag_reply/seed-1").writeText("x")
        assertThat(FuzzTargets.openReproducers(temp)).isEmpty()
        File(temp, "diag_reply/open/crash-abc").writeText("x")
        assertThat(FuzzTargets.openReproducers(temp)).containsExactly("diag_reply/open/crash-abc")
    }

    @Test
    fun openReproducerListIsBounded() {
        val open = File(temp, "t/open").apply { mkdirs() }
        repeat(FuzzTargets.MAX_OPEN_FILES + 5) { File(open, "crash-$it").writeText("") }
        assertThat(FuzzTargets.openReproducers(temp)).hasSize(FuzzTargets.MAX_OPEN_FILES)
    }
}
