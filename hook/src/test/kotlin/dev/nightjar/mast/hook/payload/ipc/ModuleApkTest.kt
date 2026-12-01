package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModuleApkTest {
    @Test
    fun theApkPathComesFromAJarFileResourceUrl() {
        val apk = "/data/app/~~abc==/dev.nightjar.mast-xyz==/base.apk"
        assertEquals(apk, ModuleApk.apkPathFromResourceUrl("jar:file:$apk!/AndroidManifest.xml"))
    }

    @Test
    fun percentEscapesAreDecodedAndPlusStaysPlus() {
        assertEquals(
            "/data/app/a b+c/base.apk",
            ModuleApk.apkPathFromResourceUrl("jar:file:/data/app/a%20b+c/base.apk!/AndroidManifest.xml"),
        )
    }

    @Test
    fun anyOtherFormGivesNoPath() {
        listOf(
            null,
            "",
            "file:/data/app/base.apk",
            "jar:file:/data/app/base.apk",
            "jar:file:relative/base.apk!/AndroidManifest.xml",
            "jar:file:/data/app/base.jar!/AndroidManifest.xml",
            "jar:file:/data/app/bad%2/base.apk!/AndroidManifest.xml",
            "jar:file:/data/app/bad%zz/base.apk!/AndroidManifest.xml",
            "jar:file:/data/app/x%00/base.apk!/AndroidManifest.xml",
            "jar:file:/data/app/base.apk%!/AndroidManifest.xml",
        ).forEach { assertNull(ModuleApk.apkPathFromResourceUrl(it), it) }
    }

    @Test
    fun aMissingLoaderOrResourceGivesNoPath() {
        assertNull(ModuleApk.pathOf(null))
        assertNull(ModuleApk.pathOf(ClassLoader.getSystemClassLoader().parent))
    }

    @Test
    fun certificateDigestsAreLowerCaseSha256Hex() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ModuleApk.sha256Hex("abc".toByteArray()),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ModuleApk.sha256Hex(ByteArray(0)),
        )
    }
}
