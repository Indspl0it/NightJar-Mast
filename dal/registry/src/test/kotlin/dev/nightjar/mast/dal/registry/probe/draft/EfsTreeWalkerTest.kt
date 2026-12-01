package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeNvStore
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class EfsTreeWalkerTest {

    private val store = FakeNvStore(files = DraftFixtures.EFS_FILES)
    private val efs = checkNotNull(ChipsetTestData.family("qualcomm").efs)
    private val familyRoot = efs.defaultRoot

    /** A walker for the root and the do-not-open folders that the chipset data names. */
    private fun walker(
        lister: EfsLister,
        root: String = familyRoot,
        maxDepth: Int = EfsTreeWalker.DEFAULT_MAX_DEPTH,
        maxEntries: Int = EfsTreeWalker.DEFAULT_MAX_ENTRIES,
        dirTimeout: Duration = 2.seconds,
        totalTimeout: Duration = 20.seconds,
    ): EfsTreeWalker = EfsTreeWalker(lister, root, maxDepth, maxEntries, dirTimeout, totalTimeout, efs.doNotOpen)

    @Test
    fun `the walker of a family uses the root and the do-not-open folders of the chipset data`() = runTest {
        val tree = EfsTreeWalker.forFamily(EfsLister.of(store), efs).walk()

        assertThat(tree.root).isEqualTo(familyRoot)
        assertThat(tree.maxDepth).isEqualTo(EfsTreeWalker.DEFAULT_MAX_DEPTH)
        assertThat(tree.rootListed).isTrue()
        assertThat(efs.doNotOpen).isNotEmpty()
        assertThat(tree.skippedDirs).isEqualTo(walker(EfsLister.of(store)).walk().skippedDirs)
    }

    @Test
    fun `no walk gives the empty tree with no root`() {
        assertThat(EfsTree.NOT_WALKED.root).isNull()
        assertThat(EfsTree.NOT_WALKED.rootListed).isFalse()
        assertThat(EfsTree.NOT_WALKED.entries).isEmpty()
    }

    @Test
    fun `the walk lists names to depth four and only calls list`() = runTest {
        val tree = walker(EfsLister.of(store)).walk()

        assertThat(tree.rootListed).isTrue()
        assertThat(tree.entries.map { it.path }).containsExactly(
            "/nv/item_files/ims",
            "/nv/item_files/ims/setting",
            "/nv/item_files/mcfg",
            "/nv/item_files/modem",
            "/nv/item_files/modem/lte",
            "/nv/item_files/modem/lte/rrc",
            "/nv/item_files/modem/lte/rrc/cap",
            "/nv/item_files/modem/lte/rrc/feature_x",
            "/nv/item_files/rfnv",
        ).inOrder()
        assertThat(tree.entries.single { it.path.endsWith("/cap") }.isDirectory).isTrue()
        assertThat(tree.entries.single { it.path.endsWith("/feature_x") }.isDirectory).isFalse()
        assertThat(store.callLog.methods().toSet()).containsExactly("list")
    }

    @Test
    fun `the never-touch folders are listed by name and never opened`() = runTest {
        val tree = walker(EfsLister.of(store)).walk()

        assertThat(tree.skippedDirs).isEqualTo(2)
        val opened = store.callLog.callsTo("list").map { it.args.single() }
        assertThat(opened).containsNoneOf("/nv/item_files/rfnv", "/nv/item_files/mcfg")
        assertThat(tree.entries.map { it.path })
            .containsNoneOf("/nv/item_files/rfnv/cal_1", "/nv/item_files/mcfg/config")
    }

    @Test
    fun `names that are not plain file names are left out and counted`() = runTest {
        val lister = EfsLister { dir ->
            if (dir != familyRoot) return@EfsLister emptyList()
            listOf(
                NvEntry("..", "$dir/..", isDirectory = true),
                NvEntry("a b", "$dir/a b", isDirectory = false),
                NvEntry("id_01234567890123", "$dir/x", isDirectory = false),
                NvEntry("", dir, isDirectory = false),
                NvEntry("good", "$dir/good", isDirectory = false),
            )
        }

        val tree = walker(lister).walk()

        assertThat(tree.badNames).isEqualTo(4)
        assertThat(tree.entries).containsExactly(EfsTreeEntry("/nv/item_files/good", isDirectory = false))
    }

    @Test
    fun `the child path comes from the parent and the name, never from the answer`() = runTest {
        val lister = EfsLister { dir ->
            if (dir == familyRoot) listOf(NvEntry("sub", "/etc", isDirectory = true)) else emptyList()
        }
        val opened = mutableListOf<String>()
        val recording = EfsLister { dir -> opened.add(dir).let { lister.list(dir) } }

        val tree = walker(recording).walk()

        assertThat(tree.entries.single().path).isEqualTo("/nv/item_files/sub")
        assertThat(opened).containsExactly("/nv/item_files", "/nv/item_files/sub").inOrder()
    }

    @Test
    fun `repeated names are kept once`() = runTest {
        val lister = EfsLister { dir ->
            if (dir == familyRoot) {
                listOf(NvEntry("a", "$dir/a", false), NvEntry("a", "$dir/a", false))
            } else {
                emptyList()
            }
        }

        assertThat(walker(lister).walk().entries).hasSize(1)
    }

    @Test
    fun `the entry limit cuts the walk and counts what it drops`() = runTest {
        val tree = walker(EfsLister.of(store), maxEntries = 2).walk()

        assertThat(tree.entries).hasSize(2)
        assertThat(tree.truncated).isGreaterThan(0)
    }

    @Test
    fun `a folder that fails is counted and the walk goes on`() = runTest {
        val lister = EfsLister { dir ->
            if (dir == "/nv/item_files/modem") error("injected list failure")
            store.list(dir)
        }

        val tree = walker(lister).walk()

        assertThat(tree.failedDirs).isEqualTo(1)
        assertThat(tree.entries.map { it.path }).contains("/nv/item_files/ims/setting")
    }

    @Test
    fun `a root that does not answer gives an unread tree`() = runTest {
        val tree = walker(EfsLister { error("no modem file system") }).walk()

        assertThat(tree.rootListed).isFalse()
        assertThat(tree.entries).isEmpty()
        assertThat(tree.failedDirs).isEqualTo(1)
    }

    @Test
    fun `a folder that hangs times out alone`() = runTest {
        val lister = EfsLister { dir ->
            if (dir == "/nv/item_files/modem") awaitCancellation()
            store.list(dir)
        }

        val tree = walker(lister, dirTimeout = 1.seconds).walk()

        assertThat(tree.failedDirs).isEqualTo(1)
        assertThat(tree.timedOut).isFalse()
        assertThat(tree.entries.map { it.path }).contains("/nv/item_files/ims/setting")
    }

    @Test
    fun `the whole walk stops at its time limit`() = runTest {
        val lister = EfsLister { dir ->
            delay(1.seconds)
            store.list(dir)
        }

        val tree = walker(lister, dirTimeout = 2.seconds, totalTimeout = 3.seconds).walk()

        assertThat(tree.timedOut).isTrue()
    }

    @Test
    fun `settings outside their range are refused`() {
        val lister = EfsLister { emptyList() }
        assertFailsWith<IllegalArgumentException> { walker(lister, root = "nv/item_files") }
        assertFailsWith<IllegalArgumentException> { walker(lister, root = "/nv/../etc") }
        assertFailsWith<IllegalArgumentException> { walker(lister, maxDepth = 5) }
        assertFailsWith<IllegalArgumentException> { walker(lister, maxEntries = 0) }
    }
}
