package dev.nightjar.mast.downloader.model

import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobModelTest {

    private val shipped: AllowList = assertNotNull(
        AllowList.parse(File("src/main/assets/allowlist.json").readText()),
        "the shipped allow-list must parse",
    )
    private val urls = JobUrls(shipped)

    private fun tileBox(zoom: Int, xs: IntRange, ys: IntRange) = assertNotNull(TileBoxJob.of(zoom, xs, ys))

    @Test
    fun onlyTheMapTileJobTypeExists() {
        val names = DownloadJob::class.java.permittedSubclasses!!.map { it.simpleName }.toSet()
        assertEquals(setOf("TileBoxJob"), names)
        assertEquals(setOf(JobKind.TileBox), JobKind.entries.toSet())
    }

    @Test
    fun theShippedAllowListHasOneHostAndNoCityPackHost() {
        assertEquals(listOf("tiles.openfreemap.org"), shipped.hosts.map { it.host })
    }

    @Test
    fun tileBoxUrlsComeFromTheTemplate() {
        val targets = urls.targetsFor(tileBox(10, 5..6, 7..7))
        assertEquals(listOf("/planet/latest/10/5/7.pbf", "/planet/latest/10/6/7.pbf"), targets.map { it.path })
        assertTrue(targets.all { it.host == "tiles.openfreemap.org" })
        assertTrue(targets.all { shipped.allows(it.host, it.path) })
    }

    @Test
    fun regionBoxIsACoarseGridCell() {
        assertEquals(GridBox(0, 0), GridBox.ofTile(4, 0, 0))
        assertEquals(GridBox(3, 5), GridBox.ofTile(8, 5 * 16 + 9, 3 * 16 + 2))
        assertEquals(GridBox(1, 2), urls.targetsFor(tileBox(5, 4..4, 2..2)).single().regionBox)
    }

    @Test
    fun badValuesAreRefused() {
        assertNull(TileBoxJob.of(17, 0..0, 0..0))
        assertNull(TileBoxJob.of(2, 0..4, 0..0))
        assertNull(TileBoxJob.of(2, -1..0, 0..0))
        assertNull(TileBoxJob.of(10, 5..4, 0..0))
        assertNull(TileBoxJob.of(12, 0..100, 0..100))
    }

    @Test
    fun templateRefusesNonDigitsAndExtraOrMissingValues() {
        val t = assertNotNull(PathTemplate.parse("/t/{a:digits}.pbf"))
        assertEquals("/t/7.pbf", t.fill(mapOf("a" to "7")))
        assertNull(t.fill(mapOf("a" to "7/../8")))
        assertNull(t.fill(mapOf("a" to "x")))
        assertNull(t.fill(mapOf("a" to "")))
        assertNull(t.fill(emptyMap()))
        assertNull(t.fill(mapOf("a" to "7", "b" to "8")))
        assertTrue(t.matches("/t/123.pbf"))
        assertFalse(t.matches("/t/123.pbf?x=1"))
        assertFalse(t.matches("/t/12a.pbf"))
        assertFalse(t.matches("/x/t/1.pbf"))
    }

    @Test
    fun malformedTemplatesAreRefused() {
        for (bad in listOf(
            "t/{a:digits}",
            "/t/{a:other}",
            "/t/{a:digits}/{a:digits}",
            "/t/{a",
            "/t/?q={a:digits}",
            "/t//x",
            "/t/../x",
            "/t/#f",
        )) {
            assertNull(PathTemplate.parse(bad), bad)
        }
    }

    @Test
    fun hostThatIsNotListedIsRefused() {
        assertFalse(shipped.allows("evil.example.com", "/planet/latest/1/1/1.pbf"))
        assertFalse(shipped.allows("tiles.openfreemap.org.evil.com", "/planet/latest/1/1/1.pbf"))
        assertFalse(shipped.allows("tiles.openfreemap.org", "/planet/latest/1/1.pbf"))
        assertFalse(shipped.allows("tiles.openfreemap.org", "/planet/latest/1/1/1.pbf?user=me"))
        assertTrue(shipped.allows("TILES.OpenFreeMap.org", "/planet/latest/1/1/1.pbf"))
    }

    @Test
    fun templateWithoutTheTileSlotsGivesNoTargets() {
        val only = assertNotNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","templates":[{"job":"tile_box","path":"/{zoom:digits}/{x:digits}"}]}]}""",
            ),
        )
        assertTrue(JobUrls(only).targetsFor(tileBox(3, 1..1, 1..1)).isEmpty())
    }

    @Test
    fun allowListParserRefusesDefects() {
        fun host(h: String) = """{"schema":1,"hosts":[{"host":"$h","templates":[{"job":"tile_box","path":"/a"}]}]}"""
        assertNotNull(AllowList.parse(host("ok.example.org")))
        for (bad in listOf(
            "EXAMPLE.org",
            "example.org:8080",
            "user@example.org",
            "10.0.0.1",
            "localhost",
            "a b.org",
            "example.org/x",
            "*.example.org",
        )) {
            assertNull(AllowList.parse(host(bad)), bad)
        }
        assertNull(AllowList.parse("not json"))
        assertNull(AllowList.parse("""{"schema":2,"hosts":[]}"""))
        assertNull(AllowList.parse("""{"schema":1,"hosts":[]}"""))
        assertNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","templates":[{"job":"tower_pack","path":"/a"}]}]}""",
            ),
        )
        assertNull(
            AllowList.parse(
                """{"schema":1,"extra":1,"hosts":[{"host":"a.example.org","templates":[{"job":"tile_box","path":"/a"}]}]}""",
            ),
        )
        val dup = """{"host":"a.example.org","templates":[{"job":"tile_box","path":"/a"}]}"""
        assertNull(AllowList.parse("""{"schema":1,"hosts":[$dup,$dup]}"""))
    }

    @Test
    fun secretQueryKeysAreKept() {
        val list = assertNotNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","secretQueryKeys":["key"],"templates":[{"job":"tile_box","path":"/a"}]}]}""",
            ),
        )
        assertEquals(setOf("key"), list.hosts.single().secretQueryKeys)
    }

    @Test
    fun shippedListHoldsOnlyTileHosts() {
        assertEquals(1, shipped.hosts.size)
        for (kind in JobKind.entries) assertNotNull(shipped.hostFor(kind))
    }

    /** No public type that builds or describes a job takes a raw URL, host or string. */
    @Test
    fun noPublicTypeTakesARawUrl() {
        val classes = listOf(
            TileBoxJob::class.java,
            DownloadJob::class.java,
            JobUrls::class.java,
            TileBoxJob.Companion::class.java,
        )
        val banned =
            setOf(String::class.java, CharSequence::class.java, java.net.URL::class.java, java.net.URI::class.java)
        for (c in classes) {
            val ctors = c.constructors
                .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }.map { it.parameterTypes }
            val methods = c.methods.filter { it.declaringClass == c && !it.isSynthetic }.map { it.parameterTypes }
            for (params in ctors + methods) {
                for (p in params) {
                    assertFalse(p in banned, "${c.simpleName} has a public parameter of type ${p.simpleName}")
                    assertFalse(p.name.startsWith("okhttp3."), "${c.simpleName} takes ${p.name}")
                }
            }
        }
        // DownloadTarget's constructor is Kotlin-internal (public in bytecode only), so no other module can call it.
        // A tile job takes only numbers.
    }
}
