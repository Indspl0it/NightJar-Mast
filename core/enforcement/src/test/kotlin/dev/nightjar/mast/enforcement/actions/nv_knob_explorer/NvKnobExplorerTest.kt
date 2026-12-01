package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import dev.nightjar.mast.enforcement.runtime.FakeLog
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test

class NvKnobExplorerTest {
    private val fs = FakeNvSource()
    private val log = FakeLog()
    private var build: String? = "TEST_BUILD_1"
    private val defaults = mutableMapOf<String, CarrierDefault>()

    @Test
    fun `a listing returns every entry across pages with size and type`() = runTest {
        repeat(250) { fs.file("$TEST_DIR/item_${it.toString().padStart(3, '0')}", ByteArray(it % 7)) }
        fs.dir("$TEST_DIR/sub")
        val explorer = explorer()

        val all = mutableListOf<ExplorerEntry>()
        var offset = 0
        do {
            val page = explorer.list(TEST_DIR, offset) as ListingResult.Listed
            all += page.entries
            offset += page.entries.size
            assertThat(page.resultCode).isEqualTo(ListingResult.OK)
        } while (offset < page.total)

        assertThat(all).hasSize(251)
        assertThat(all.map { it.name }).isInStrictOrder()
        val sub = all.single { it.name == "sub" }
        assertThat(sub.type).isEqualTo(EntryType.DIRECTORY)
        assertThat(sub.sizeBytes).isNull()
        val item = all.single { it.name == "item_013" }
        assertThat(item.type).isEqualTo(EntryType.FILE)
        assertThat(item.sizeBytes).isEqualTo(6L)
    }

    @Test
    fun `entries with a bad name or path from the bridge are dropped`() = runTest {
        fs.file("$TEST_DIR/good", byteArrayOf(1))
        fs.extra += NvEntry("..", "$TEST_DIR/..", true)
        fs.extra += NvEntry("a/b", "$TEST_DIR/a/b", false)
        fs.extra += NvEntry("elsewhere", "/nv/item_files/other/elsewhere", false)
        fs.extra += NvEntry("good", "$TEST_DIR/good", false)

        val page = explorer().list(TEST_DIR) as ListingResult.Listed

        assertThat(page.entries.map { it.name }).containsExactly("good")
        assertThat(page.dropped).isEqualTo(4)
    }

    @Test
    fun `the explorer applies no path ban of its own and lists and shows every file`() = runTest {
        fs.dir(TEST_DIR)
        fs.file("$TEST_DIR/first", byteArrayOf(1))
        fs.file("$TEST_DIR/second", byteArrayOf(2))
        val explorer = explorer()

        val page = explorer.list(TEST_DIR) as ListingResult.Listed

        assertThat(page.entries.map { it.name }).containsExactly("first", "second").inOrder()
        assertThat(explorer.inspect("$TEST_DIR/first")).isInstanceOf(InspectResult.Shown::class.java)
        assertThat(explorer.inspect("$TEST_DIR/second")).isInstanceOf(InspectResult.Shown::class.java)
    }

    @Test
    fun `a known path shows its description, bytes, carrier default and the differs flag`() = runTest {
        val path = "/nv/item_files/modem/test/knob_a"
        fs.file(path, byteArrayOf(0))
        defaults[path] = CarrierDefault.Value(byteArrayOf(1))
        val explorer = explorer()

        val view = (explorer.inspect(path) as InspectResult.Shown).view

        assertThat(view.knob?.description).isEqualTo("@string/test_knob_a")
        assertThat((view.current as NvValue.Present).shownHex).isEqualTo("00")
        assertThat(view.carrierDefault).isEqualTo(CarrierDefault.Value(byteArrayOf(1)))
        assertThat(view.differs).isTrue()
        assertThat(view.match).isEqualTo(CatalogueMatch.MATCHED)

        defaults[path] = CarrierDefault.Value(byteArrayOf(0))
        assertThat((explorer.inspect(path) as InspectResult.Shown).view.differs).isFalse()
        defaults[path] = CarrierDefault.Unknown("x")
        assertThat((explorer.inspect(path) as InspectResult.Shown).view.differs).isNull()
    }

    @Test
    fun `the differs flag is set only when both values are known`() {
        val present = NvValue.Present(byteArrayOf(1), 16)

        assertThat(NvKnobExplorer.differs(present, CarrierDefault.Value(byteArrayOf(1)))).isFalse()
        assertThat(NvKnobExplorer.differs(present, CarrierDefault.Value(byteArrayOf(2)))).isTrue()
        assertThat(NvKnobExplorer.differs(present, CarrierDefault.NotSet)).isNull()
        assertThat(NvKnobExplorer.differs(NvValue.Absent, CarrierDefault.Value(byteArrayOf(1)))).isTrue()
        assertThat(NvKnobExplorer.differs(NvValue.Absent, CarrierDefault.NotSet)).isFalse()
        assertThat(NvKnobExplorer.differs(NvValue.Unknown("timeout"), CarrierDefault.NotSet)).isNull()
    }

    @Test
    fun `an unknown path is shown as not in the catalogue, a missing default as unknown`() = runTest {
        val path = "$TEST_DIR/other"
        fs.file(path, ByteArray(10_000) { 7 })
        val explorer = explorer(defaultsBound = false)

        val view = (explorer.inspect(path) as InspectResult.Shown).view

        assertThat(view.match).isEqualTo(CatalogueMatch.NOT_IN_CATALOGUE)
        assertThat(view.carrierDefault).isEqualTo(CarrierDefault.Unknown(NvKnobExplorer.NO_SOURCE))
        val current = view.current as NvValue.Present
        assertThat(current.sizeBytes).isEqualTo(10_000)
        assertThat(current.truncated).isTrue()
        assertThat(current.shownHex).hasLength(ExplorerConfig.DEFAULT.maxShownBytes * 2)
    }

    @Test
    fun `after a modem update the catalogue match is made again`() = runTest {
        val explorer = explorer()

        val first = explorer.open()
        assertThat(first.knobs.associate { it.knob.path.substringAfterLast('/') to it.match }).containsExactly(
            "knob_a", CatalogueMatch.MATCHED,
            "knob_b", CatalogueMatch.MATCHED,
        )
        assertThat(first.buildChanged).isFalse()

        build = "TEST_BUILD_2"
        val second = explorer.open()

        assertThat(second.build).isEqualTo("TEST_BUILD_2")
        assertThat(second.buildChanged).isTrue()
        assertThat(second.knobs.associate { it.knob.path.substringAfterLast('/') to it.match }).containsExactly(
            "knob_a", CatalogueMatch.NOT_CHECKED_FOR_BUILD,
            "knob_b", CatalogueMatch.MATCHED,
        )
        assertThat(explorer.session.value).isEqualTo(second)

        build = null
        assertThat(explorer.open().knobs.map { it.match }.toSet())
            .containsExactly(CatalogueMatch.NOT_CHECKED_FOR_BUILD)
    }

    @Test
    fun `a listing that times out or fails records the result code`() = runTest {
        fs.listMode = ListMode.HANG
        assertThat(explorer().list(TEST_DIR)).isEqualTo(ListingResult.Failed(NvKnobExplorer.TIMEOUT))

        fs.listMode = ListMode.THROW
        assertThat(explorer().list(TEST_DIR)).isEqualTo(ListingResult.Failed("IllegalStateException"))
    }

    @Test
    fun `without modem file access the explorer is not available`() = runTest {
        val explorer = NvKnobExplorer(null, null, null, null, log)

        assertThat(explorer.list(TEST_DIR)).isEqualTo(ListingResult.Unavailable)
        assertThat(explorer.inspect("$TEST_DIR/x")).isEqualTo(InspectResult.Unavailable)
        assertThat(explorer.open().catalogueLoaded).isFalse()
    }

    private fun explorer(defaultsBound: Boolean = true): NvKnobExplorer = NvKnobExplorer(
        source = fs,
        catalogSource = KnobCatalogSource { resource("catalogue.json") },
        defaults = if (defaultsBound) CarrierDefaults { defaults[it] ?: CarrierDefault.NotSet } else null,
        builds = ModemBuildSource { build },
        log = log,
    )

    private enum class ListMode { NORMAL, HANG, THROW }

    /** An in-memory modem file system. [calls] records every access. */
    private class FakeNvSource : ReadOnlyNvSource {
        val files = mutableMapOf<String, ByteArray>()
        val dirs = mutableSetOf<String>()
        val extra = mutableListOf<NvEntry>()
        val calls = mutableListOf<String>()
        var listMode = ListMode.NORMAL
        var onStat: () -> Unit = {}

        fun file(path: String, bytes: ByteArray) {
            files[path] = bytes
        }

        fun dir(path: String) {
            dirs += path
        }

        override suspend fun list(dir: String): List<NvEntry> {
            calls += "list $dir"
            when (listMode) {
                ListMode.HANG -> awaitCancellation()
                ListMode.THROW -> error("bridge error")
                ListMode.NORMAL -> Unit
            }
            val children = (files.keys.map { it to false } + dirs.map { it to true })
                .filter { (path, _) -> path.substringBeforeLast('/') == dir }
                .map { (path, isDir) -> NvEntry(path.substringAfterLast('/'), path, isDir) }
            return children + extra
        }

        override suspend fun stat(path: String): NvStat? {
            calls += "stat $path"
            onStat()
            return when {
                path in dirs -> NvStat(path, 0, true, 0)
                else -> files[path]?.let { NvStat(path, it.size.toLong(), false, 0) }
            }
        }

        override suspend fun read(path: String): NvReadResult {
            calls += "read $path"
            return files[path]?.let { NvReadResult.Present(it) } ?: NvReadResult.Absent
        }
    }

    companion object {
        const val TEST_DIR: String = "/nv/item_files/modem/test"

        fun resource(name: String): String =
            requireNotNull(NvKnobExplorerTest::class.java.classLoader?.getResource("actions/nv_knob_explorer/$name"))
                .readText()
    }
}
