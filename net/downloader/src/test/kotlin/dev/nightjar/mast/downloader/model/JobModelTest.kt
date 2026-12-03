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

    private fun regionFile(id: String = "in-karnataka", build: String = "20261201") =
        assertNotNull(RegionFileJob.of(id, build))

    @Test
    fun onlyTheManifestAndRegionFileJobTypesExist() {
        val names = DownloadJob::class.java.permittedSubclasses!!.map { it.simpleName }.toSet()
        assertEquals(setOf("ManifestJob", "RegionFileJob"), names)
        assertEquals(setOf(JobKind.Manifest, JobKind.RegionFile), JobKind.entries.toSet())
    }

    @Test
    fun theShippedAllowListHasOneHostAndNoTileHost() {
        assertEquals(1, shipped.hosts.size)
        assertFalse(shipped.hosts.any { it.host.contains("openfreemap") })
        for (kind in JobKind.entries) assertNotNull(shipped.hostFor(kind))
    }

    @Test
    fun regionFileUrlComesFromTheTemplate() {
        val targets = urls.targetsFor(regionFile())
        assertEquals(listOf("/v1/regions/in-karnataka/20261201.pmtiles"), targets.map { it.path })
        assertTrue(targets.all { shipped.allows(it.host, it.path) })
        assertEquals("in-karnataka", targets.single().regionId)
    }

    @Test
    fun manifestAndSignatureUrlsComeFromTheirOwnTemplates() {
        assertEquals(listOf("/v1/manifest.json"), urls.targetsFor(ManifestJob.MANIFEST).map { it.path })
        assertEquals(listOf("/v1/manifest.json.sig"), urls.targetsFor(ManifestJob.SIGNATURE).map { it.path })
        assertNull(urls.targetsFor(ManifestJob.MANIFEST).single().regionId)
    }

    @Test
    fun badRegionValuesAreRefused() {
        assertNull(RegionFileJob.of("", "20261201"))
        assertNull(RegionFileJob.of("In-Karnataka", "20261201"))
        assertNull(RegionFileJob.of("in_karnataka", "20261201"))
        assertNull(RegionFileJob.of("in-karnataka/../x", "20261201"))
        assertNull(RegionFileJob.of("-in", "20261201"))
        assertNull(RegionFileJob.of("in-", "20261201"))
        assertNull(RegionFileJob.of("a".repeat(49), "20261201"))
        assertNull(RegionFileJob.of("in-karnataka", ""))
        assertNull(RegionFileJob.of("in-karnataka", "2026x201"))
        // Ten digits could pass for an identifier, so a build has at most nine.
        assertNull(RegionFileJob.of("in-karnataka", "1234567890"))
        assertNotNull(RegionFileJob.of("in-karnataka", "123456789"))
        assertNotNull(RegionFileJob.of("a".repeat(48), "1"))
        assertNotNull(RegionFileJob.of("x", "1"))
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
    fun slugPlaceholderAcceptsOnlyLowerCaseWordsAndDashes() {
        val t = assertNotNull(PathTemplate.parse("/r/{region:slug}.pmtiles"))
        assertEquals("/r/in-karnataka.pmtiles", t.fill(mapOf("region" to "in-karnataka")))
        assertNull(t.fill(mapOf("region" to "IN")))
        assertNull(t.fill(mapOf("region" to "a/b")))
        assertNull(t.fill(mapOf("region" to "a.b")))
        assertNull(t.fill(mapOf("region" to "a b")))
        assertTrue(t.matches("/r/lu.pmtiles"))
        assertFalse(t.matches("/r/LU.pmtiles"))
        assertFalse(t.matches("/r/a/b.pmtiles"))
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
        val host = shipped.hostFor(JobKind.RegionFile)!!.host
        val path = "/v1/regions/in-karnataka/20261201.pmtiles"
        assertTrue(shipped.allows(host, path))
        assertFalse(shipped.allows("evil.example.com", path))
        assertFalse(shipped.allows("$host.evil.com", path))
        assertFalse(shipped.allows(host, "/v1/regions/in-karnataka.pmtiles"))
        assertFalse(shipped.allows(host, "$path?user=me"))
        assertFalse(shipped.allows(host, "/v1/regions/IN/20261201.pmtiles"))
        assertTrue(shipped.allows(host.uppercase(), path))
    }

    @Test
    fun templateWithoutTheRegionSlotsGivesNoTargets() {
        val only = assertNotNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","templates":[{"job":"region_file","path":"/{zoom:digits}/{x:digits}"}]}]}""",
            ),
        )
        assertTrue(JobUrls(only).targetsFor(regionFile()).isEmpty())
    }

    @Test
    fun allowListParserRefusesDefects() {
        fun host(h: String) = """{"schema":1,"hosts":[{"host":"$h","templates":[{"job":"region_file","path":"/a"}]}]}"""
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
        // The tile job of the earlier versions no longer exists.
        assertNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","templates":[{"job":"tile_box","path":"/a"}]}]}""",
            ),
        )
        assertNull(
            AllowList.parse(
                """{"schema":1,"extra":1,"hosts":[{"host":"a.example.org","templates":[{"job":"region_file","path":"/a"}]}]}""",
            ),
        )
        val dup = """{"host":"a.example.org","templates":[{"job":"region_file","path":"/a"}]}"""
        assertNull(AllowList.parse("""{"schema":1,"hosts":[$dup,$dup]}"""))
    }

    @Test
    fun secretQueryKeysAreKept() {
        val list = assertNotNull(
            AllowList.parse(
                """{"schema":1,"hosts":[{"host":"a.example.org","secretQueryKeys":["key"],"templates":[{"job":"region_file","path":"/a"}]}]}""",
            ),
        )
        assertEquals(setOf("key"), list.hosts.single().secretQueryKeys)
    }

    /** No public type that builds or describes a job takes a raw URL or host. Region values are checked strings. */
    @Test
    fun noPublicTypeTakesARawUrl() {
        val classes = listOf(
            RegionFileJob::class.java,
            ManifestJob::class.java,
            DownloadJob::class.java,
            JobUrls::class.java,
        )
        val banned = setOf(CharSequence::class.java, java.net.URL::class.java, java.net.URI::class.java)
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
    }
}
