package dev.nightjar.mast.quality.static.fuzz

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.static.bridgeexec.BridgeTree
import java.io.File
import org.junit.Test

/**
 * The fuzz campaign check on the real repository: every parser in `quality/fuzz-corpus/TARGETS.txt`
 * has its fuzz target in the bridge, every bridge target is listed, and no open reproducer is
 * waiting. The release build runs this check, so a missing target or an open reproducer blocks
 * a release.
 */
class FuzzTargetCheckTest {

    private val bridge: File = BridgeTree.bridgeDir()
    private val repo: File = bridge.absoluteFile.parentFile
    private val corpus = File(repo, "quality/fuzz-corpus")
    private val listFile = File(corpus, "TARGETS.txt")

    private fun list(): TargetList {
        assertWithMessage("$listFile is missing").that(listFile.isFile).isTrue()
        assertWithMessage("$listFile is larger than ${FuzzTargets.MAX_LIST_BYTES} bytes")
            .that(listFile.length())
            .isAtMost(FuzzTargets.MAX_LIST_BYTES)
        return FuzzTargets.parseList(listFile.readText())
    }

    @Test
    fun theTargetListIsWellFormed() {
        val parsed = list()
        assertWithMessage("problems in TARGETS.txt:\n" + parsed.problems.joinToString("\n"))
            .that(parsed.problems)
            .isEmpty()
        assertWithMessage("TARGETS.txt lists no required target")
            .that(parsed.targets.filter { it.state == TargetState.REQUIRED })
            .isNotEmpty()
    }

    @Test
    fun everyListedTargetExistsAndEveryBridgeTargetIsListed() {
        val targets = FuzzTargets.bridgeTargets(bridge)
        assertWithMessage("no fuzz targets found under $bridge/crates").that(targets).isNotEmpty()
        val problems = FuzzTargets.compare(list().targets, targets)
        assertWithMessage("fuzz target list and bridge differ:\n" + problems.joinToString("\n"))
            .that(problems)
            .isEmpty()
    }

    @Test
    fun noOpenReproducerBlocksARelease() {
        val open = FuzzTargets.openReproducers(corpus)
        assertWithMessage(
            "open fuzz reproducers block a release. Fix each one, then move it out of open/:\n" +
                open.joinToString("\n"),
        ).that(open).isEmpty()
    }
}
