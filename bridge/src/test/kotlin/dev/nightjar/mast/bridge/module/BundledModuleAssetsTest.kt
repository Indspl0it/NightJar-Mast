package dev.nightjar.mast.bridge.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import org.junit.Test

class BundledModuleAssetsTest {

    private val sha = "cd".repeat(32)

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun assets(files: Map<String, ByteArray>): (String) -> InputStream? = { path -> files[path]?.let(::ByteArrayInputStream) }

    private val goodZip = zip("META-INF/x" to "y", "module.prop" to "id=nightjar_mast\nversion=1.4.0\nversionCode=140\n")

    @Test
    fun theSidecarHashAndTheModulePropGiveTheBundledModule() {
        val files = mapOf(
            BundledModuleAssets.ZIP_ASSET to goodZip,
            BundledModuleAssets.SHA_ASSET to "$sha  nightjar-mast.zip\n".toByteArray(),
        )

        val module = assertIs<BundledModuleAssets.Loaded.Ready>(BundledModuleAssets.load(assets(files))).module

        assertEquals(sha, module.sha256)
        assertEquals(140L, module.versionCode)
        assertEquals("1.4.0", module.versionName)
        assertEquals(goodZip.toList(), module.open().use { it.readBytes() }.toList())
    }

    @Test
    fun anUpperCaseHashIsReadAsLowerCase() {
        val files = mapOf(BundledModuleAssets.ZIP_ASSET to goodZip, BundledModuleAssets.SHA_ASSET to sha.uppercase().toByteArray())

        assertEquals(sha, assertIs<BundledModuleAssets.Loaded.Ready>(BundledModuleAssets.load(assets(files))).module.sha256)
    }

    @Test
    fun missingOrBrokenAssetsAreReportedNotThrown() {
        assertEquals(BundledModuleAssets.Loaded.MissingZip, BundledModuleAssets.load(assets(emptyMap())))
        assertEquals(BundledModuleAssets.Loaded.MissingHash, BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to goodZip))))
        assertEquals(
            BundledModuleAssets.Loaded.BadHash,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to goodZip, BundledModuleAssets.SHA_ASSET to "not a hash".toByteArray()))),
        )
        assertEquals(
            BundledModuleAssets.Loaded.BadHash,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to goodZip, BundledModuleAssets.SHA_ASSET to ByteArray(600) { 'a'.code.toByte() }))),
        )
        val noProp = zip("other.txt" to "x")
        assertEquals(
            BundledModuleAssets.Loaded.BadModuleProp,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to noProp, BundledModuleAssets.SHA_ASSET to sha.toByteArray()))),
        )
        val badCode = zip("module.prop" to "versionCode=-1\n")
        assertEquals(
            BundledModuleAssets.Loaded.BadModuleProp,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to badCode, BundledModuleAssets.SHA_ASSET to sha.toByteArray()))),
        )
        assertEquals(
            BundledModuleAssets.Loaded.BadModuleProp,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to "not a zip".toByteArray(), BundledModuleAssets.SHA_ASSET to sha.toByteArray()))),
        )
    }

    @Test
    fun aNestedModulePropDoesNotCount() {
        val nested = zip("sub/module.prop" to "versionCode=5\n")

        assertEquals(
            BundledModuleAssets.Loaded.BadModuleProp,
            BundledModuleAssets.load(assets(mapOf(BundledModuleAssets.ZIP_ASSET to nested, BundledModuleAssets.SHA_ASSET to sha.toByteArray()))),
        )
    }
}
