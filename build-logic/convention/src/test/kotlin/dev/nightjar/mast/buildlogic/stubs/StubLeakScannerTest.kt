package dev.nightjar.mast.buildlogic.stubs

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StubLeakScannerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun listsTheClassesADexFileDefinesAndSkipsTheOnesItOnlyUses() {
        val dex = dex(
            defined = listOf("Ldev/nightjar/mast/app/Main;", "Lcom/android/internal/telephony/Phone;"),
            used = listOf("Landroid/telephony/TelephonyManager;"),
        )

        assertThat(DexClasses.definedClasses(dex))
            .containsExactly("dev.nightjar.mast.app.Main", "com.android.internal.telephony.Phone")
            .inOrder()
    }

    @Test
    fun aDexFileWithoutClassesGivesAnEmptyList() {
        val empty = dex(defined = emptyList(), used = listOf("Ljava/lang/Object;"))

        assertThat(DexClasses.definedClasses(empty)).isEmpty()
    }

    @Test
    fun aMalformedDexFileIsRefusedWithAClearError() {
        assertThrows(IllegalArgumentException::class.java) { DexClasses.definedClasses(ByteArray(10)) }
        val bad = dex(defined = listOf("Lcom/example/A;"), used = emptyList())
        // Point the first class definition at a type that does not exist.
        val classTable = ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).getInt(0x64)
        ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(classTable, 99)
        assertThrows(IllegalArgumentException::class.java) { DexClasses.definedClasses(bad) }
    }

    @Test
    fun aTableCountLargerThanTheFileIsRefusedBeforeAnyEntryIsRead() {
        listOf(0x38, 0x40, 0x60).forEach { header ->
            val bad = dex(defined = listOf("Lcom/example/A;"), used = emptyList())
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(header, -1)
            assertThrows(IllegalArgumentException::class.java) { DexClasses.definedClasses(bad) }
        }
    }

    @Test
    fun aTableOffsetPastTheEndOfTheFileIsRefused() {
        val bad = dex(defined = listOf("Lcom/example/A;"), used = emptyList())
        ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(0x64, -8)
        assertThrows(IllegalArgumentException::class.java) { DexClasses.definedClasses(bad) }
    }

    @Test
    fun aClassInAStubPackageOrBelowItIsALeak() {
        val prefixes = listOf("com.android.internal.telephony", "de.robv.android.xposed")

        assertThat(StubLeakScanner.isStubClass("com.android.internal.telephony.Phone", prefixes)).isTrue()
        assertThat(StubLeakScanner.isStubClass("com.android.internal.telephony.gsm.GsmMmiCode", prefixes)).isTrue()
        assertThat(StubLeakScanner.isStubClass("de.robv.android.xposed.XposedBridge", prefixes)).isTrue()
        assertThat(StubLeakScanner.isStubClass("com.android.internal.telephonyx.Other", prefixes)).isFalse()
        assertThat(StubLeakScanner.isStubClass("dev.nightjar.mast.app.Main", prefixes)).isFalse()
    }

    @Test
    fun readsThePackageFromJavaAndKotlinSources() {
        val java = "/* AOSP: frameworks/base */\npackage com.android.internal.telephony;\n\npublic class Phone {}"
        assertThat(StubLeakScanner.packageOf(java)).isEqualTo("com.android.internal.telephony")
        val kotlin = "package de.robv.android.xposed\n\nclass A"
        assertThat(StubLeakScanner.packageOf(kotlin)).isEqualTo("de.robv.android.xposed")
        assertThat(StubLeakScanner.packageOf("class InDefaultPackage")).isNull()
    }

    @Test
    fun packagesBelowAnotherStubPackageAreFolded() {
        val packages = listOf("a.b.c", "a.b", "x.y", "a.bc", "x.y")

        assertThat(StubLeakScanner.prefixes(packages)).containsExactly("a.b", "a.bc", "x.y").inOrder()
    }

    @Test
    fun scansEveryClassesDexFileOfAnApk() {
        val apk = apk(
            "classes.dex" to dex(defined = listOf("Ldev/nightjar/mast/app/Main;"), used = emptyList()),
            "classes2.dex" to dex(defined = listOf("Lde/robv/android/xposed/XposedBridge;"), used = emptyList()),
            "assets/classes3.dex" to dex(defined = listOf("Lde/robv/android/xposed/Hidden;"), used = emptyList()),
            "res/raw/data.bin" to byteArrayOf(1, 2, 3),
        )

        assertThat(StubLeakScanner.leaksInApk(apk, listOf("de.robv.android.xposed")))
            .containsExactly("classes2.dex: de.robv.android.xposed.XposedBridge")
    }

    @Test
    fun anApkThatOnlyCallsFrameworkClassesHasNoLeak() {
        val apk = apk(
            "classes.dex" to dex(
                defined = listOf("Ldev/nightjar/mast/app/Main;"),
                used = listOf("Lcom/android/internal/telephony/Phone;", "Lde/robv/android/xposed/XposedBridge;"),
            ),
        )

        val prefixes = listOf("com.android.internal.telephony", "de.robv.android.xposed")

        assertThat(StubLeakScanner.leaksInApk(apk, prefixes)).isEmpty()
    }

    @Test
    fun anApkWithABrokenDexNamesTheFile() {
        val apk = apk("classes.dex" to byteArrayOf(1, 2, 3))

        val error = assertThrows(IllegalArgumentException::class.java) {
            StubLeakScanner.leaksInApk(apk, listOf("a.b"))
        }
        assertThat(error).hasMessageThat().contains("classes.dex cannot be read")
    }

    private fun apk(vararg entries: Pair<String, ByteArray>): File {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    /**
     * A minimal dex file: a header, a string table, a type table, a class definition table and
     * the string data. [defined] classes get a class definition, [used] types only a type entry.
     */
    private fun dex(defined: List<String>, used: List<String>): ByteArray {
        val types = defined + used
        val stringsAt = HEADER
        val typesAt = stringsAt + types.size * 4
        val classesAt = typesAt + types.size * 4
        val dataAt = classesAt + defined.size * CLASS_DEF
        val data = ByteArrayOutputStream()
        val stringOffsets = types.map { descriptor ->
            val offset = dataAt + data.size()
            data.write(descriptor.length) // all test names are shorter than 128 characters
            data.write(descriptor.toByteArray(Charsets.UTF_8))
            data.write(0)
            offset
        }
        val out = ByteBuffer.allocate(dataAt + data.size()).order(ByteOrder.LITTLE_ENDIAN)
        out.put(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00))
        out.putInt(0x38, types.size).putInt(0x3C, stringsAt)
        out.putInt(0x40, types.size).putInt(0x44, typesAt)
        out.putInt(0x60, defined.size).putInt(0x64, classesAt)
        stringOffsets.forEachIndexed { index, offset -> out.putInt(stringsAt + index * 4, offset) }
        types.indices.forEach { index -> out.putInt(typesAt + index * 4, index) }
        defined.indices.forEach { index -> out.putInt(classesAt + index * CLASS_DEF, index) }
        out.position(dataAt)
        out.put(data.toByteArray())
        return out.array()
    }

    private companion object {
        const val HEADER = 0x70
        const val CLASS_DEF = 32
    }
}
