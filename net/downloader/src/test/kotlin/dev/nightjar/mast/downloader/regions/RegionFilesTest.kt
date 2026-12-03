package dev.nightjar.mast.downloader.regions

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegionFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var space = 5_000L
    private val root by lazy { folder.newFolder("regions") }
    private val files by lazy { RegionFiles(root, usableSpace = { space }) }

    @Test
    fun everyPathIsBuiltFromACheckedRegionAndBuildAndStaysUnderTheRoot() {
        assertEquals(File(root, "aa/20261201.pmtiles"), files.file("aa", "20261201"))
        assertEquals(File(root, "aa/20261201.pmtiles.part"), files.partFile("aa", "20261201"))
        for (id in listOf("../x", "a/b", "A", "", "-a", "a\\b", "a".repeat(49))) {
            assertNull(files.file(id, "1"), id)
            assertNull(files.partFile(id, "1"), id)
            assertNull(files.prepare(id, "1"), id)
        }
        for (build in listOf("", "x", "1234567890", "../1", "1.5")) {
            assertNull(files.file("aa", build), build)
        }
    }

    @Test
    fun freeSpaceIsTheValueOfTheStorageAndNeverBelowZero() {
        assertEquals(5_000L, files.freeBytes())
        space = -3L
        assertEquals(0L, files.freeBytes())
        val unreadable = RegionFiles(root, usableSpace = { throw SecurityException("no") })
        assertEquals(Long.MAX_VALUE, unreadable.freeBytes())
    }

    @Test
    fun aCommitMovesThePartToTheFinalNameAndReplacesAnOlderFile() {
        files.prepare("aa", "1")
        val final = files.file("aa", "1")!!
        val part = files.partFile("aa", "1")!!
        final.writeBytes(byteArrayOf(1))
        part.writeBytes(byteArrayOf(2, 3))

        files.commit(part, final)

        assertFalse(part.exists())
        assertEquals(listOf<Byte>(2, 3), final.readBytes().toList())
    }

    @Test
    fun aCommitOfAMissingPartFailsWithAnIoErrorAndLeavesTheFinalFile() {
        files.prepare("aa", "1")
        val final = files.file("aa", "1")!!
        final.writeBytes(byteArrayOf(1))

        assertFailsWith<java.io.IOException> { files.commit(files.partFile("aa", "1")!!, final) }
        assertEquals(listOf<Byte>(1), final.readBytes().toList())
    }

    @Test
    fun deleteRemovesBothFilesOfOneBuildAndNoOtherBuild() {
        files.prepare("aa", "1")
        files.file("aa", "1")!!.writeBytes(byteArrayOf(1))
        files.partFile("aa", "1")!!.writeBytes(byteArrayOf(1))
        files.file("aa", "2")!!.writeBytes(byteArrayOf(1))

        assertTrue(files.delete("aa", "1"))

        assertFalse(files.file("aa", "1")!!.exists())
        assertFalse(files.partFile("aa", "1")!!.exists())
        assertTrue(files.file("aa", "2")!!.exists())
        assertTrue(files.delete("../x", "1"), "a name that is not valid has nothing to delete")
    }

    @Test
    fun sizesAreZeroForMissingFiles() {
        assertEquals(0L to 0L, files.sizes("aa", "1"))
        files.prepare("aa", "1")
        files.file("aa", "1")!!.writeBytes(ByteArray(7))
        files.partFile("aa", "1")!!.writeBytes(ByteArray(3))
        assertEquals(7L to 3L, files.sizes("aa", "1"))
    }

    @Test
    fun theListOfEntriesSkipsEveryNameThatIsNotARegionFile() {
        files.prepare("aa", "1")
        files.file("aa", "1")!!.writeBytes(ByteArray(1))
        files.partFile("aa", "2")!!.writeBytes(ByteArray(1))
        File(root, "aa/notes.txt").writeText("x")
        File(root, "aa/12345678901.pmtiles").writeText("x")
        File(root, "Bad Name").mkdirs()
        File(root, "Bad Name/1.pmtiles").writeText("x")
        File(root, "manifest.json").writeText("{}")

        val entries = files.entries().sortedBy { it.build }

        assertEquals(listOf("1" to false, "2" to true), entries.map { it.build to it.partial })
        assertEquals(listOf("aa", "aa"), entries.map { it.regionId })
    }
}
