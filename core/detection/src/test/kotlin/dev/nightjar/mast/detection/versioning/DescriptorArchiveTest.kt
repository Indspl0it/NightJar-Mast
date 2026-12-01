package dev.nightjar.mast.detection.versioning

import dev.nightjar.mast.detection.runtime.compile.AnalyzerAsset
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import dev.nightjar.mast.detection.runtime.compile.AnalyzerListing
import dev.nightjar.mast.detection.runtime.compile.DescriptorLoader
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DescriptorArchiveTest {

    private val dir: File = Files.createTempDirectory("archive").toFile()

    @After
    fun cleanUp() {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    private fun text(id: String, version: Int, note: String = "") =
        "# $note\nid: $id\nversion: $version\nkind: signature\n"

    private val v1 = text("null_cipher", 1)
    private val v2 = text("null_cipher", 2)
    private val other = text("paging_rate", 1)

    @Test
    fun installedDescriptorNamesItsVersionAndHash() {
        val archive = DescriptorArchive(dir)
        val update = archive.recordInstalled(
            listOf(InstalledDescriptor("null_cipher", 1, v1), InstalledDescriptor("paging_rate", 1, other)),
            nowMs = T0,
        )
        assertEquals(ArchiveUpdate(added = 2, retired = 0, tooLarge = 0, dropped = 0, saved = true), update)
        val provenance = archive.provenance("null_cipher", 1)
        assertEquals(Provenance("null_cipher", 1, Fingerprint.sha256(v1)), provenance)
        assertEquals("null_cipher@1", provenance?.label)
        assertEquals(v1, archive.descriptorText("null_cipher", 1, Fingerprint.sha256(v1)))
    }

    @Test
    fun previousVersionStaysForReplayAfterAnUpdate() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        val update = archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        assertEquals(1, update.added)
        assertEquals(1, update.retired)
        val old = archive.entries().first { it.version == 1 }
        assertEquals(T1, old.retiredMs)
        assertEquals(Fingerprint.sha256(v1), archive.provenance("null_cipher", 1)?.sha256)
        assertEquals(v1, archive.descriptorText("null_cipher", 1, Fingerprint.sha256(v1)))
        assertNull(archive.entries().first { it.version == 2 }.retiredMs)
    }

    @Test
    fun retiredVersionIsRemovedNinetyDaysAfterItWasRetired() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        assertEquals(0, archive.prune(T1 + DescriptorArchive.RETENTION_MS - 1, oldestRawEventMs = null))
        assertEquals(1, archive.prune(T1 + DescriptorArchive.RETENTION_MS, oldestRawEventMs = null))
        assertNull(archive.descriptorText("null_cipher", 1, Fingerprint.sha256(v1)))
        assertNull(archive.provenance("null_cipher", 1)?.sha256)
        assertFalse(File(dir, Fingerprint.sha256(v1) + ".yaml").exists())
        assertTrue(File(dir, Fingerprint.sha256(v2) + ".yaml").exists())
    }

    @Test
    fun retiredVersionGoesEarlierWhenTheRawEventsOfItsTimeAreGone() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        assertEquals(0, archive.prune(T1 + DAY, oldestRawEventMs = T1 - DAY))
        assertEquals(1, archive.prune(T1 + DAY, oldestRawEventMs = T1))
        // The installed version is never removed.
        assertEquals(0, archive.prune(T1 + 1_000 * DAY, oldestRawEventMs = T1 + 999 * DAY))
        assertEquals(listOf(2), archive.entries().map { it.version })
    }

    @Test
    fun clockThatWentBackNeverRemovesByAge() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(emptyList(), T1)
        assertEquals(0, archive.prune(T0, oldestRawEventMs = null))
    }

    @Test
    fun reinstalledVersionIsNotRetired() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(emptyList(), T1)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T1 + DAY)
        val entry = archive.entries().single()
        assertNull(entry.retiredMs)
        assertEquals(T0, entry.firstSeenMs)
    }

    @Test
    fun changedFileWithTheSameVersionIsAConflict() {
        val archive = DescriptorArchive(dir)
        val changed = text("null_cipher", 1, "edited")
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, changed)), T1)
        val provenance = archive.provenance("null_cipher", 1)
        assertEquals(Fingerprint.sha256(changed), provenance?.sha256)
        assertTrue(provenance?.conflict == true)
    }

    @Test
    fun unknownVersionHasNoHash() {
        val archive = DescriptorArchive(dir)
        assertEquals(Provenance("null_cipher", 9, null), archive.provenance("null_cipher", 9))
        assertNull(archive.provenance("", 1))
        assertNull(archive.provenance("null_cipher", 0))
        assertNull(archive.descriptorText("null_cipher", 9, Fingerprint.sha256(v1)))
    }

    @Test
    fun archiveSurvivesARestart() {
        DescriptorArchive(dir).apply {
            recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
            recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        }
        val reloaded = DescriptorArchive(dir)
        assertEquals(0, reloaded.skippedLines)
        assertEquals(listOf(T1, null), reloaded.entries().map { it.retiredMs })
        assertEquals(v1, reloaded.descriptorText("null_cipher", 1, Fingerprint.sha256(v1)))
    }

    @Test
    fun brokenIndexLinesAreSkipped() {
        DescriptorArchive(dir).recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        val index = File(dir, "index.tsv")
        index.appendText("broken line\nnull_cipher\t0\t${"a".repeat(64)}\t1\t-\t1\nx\t1\tNOTHEX\t1\t-\t1\n")
        val reloaded = DescriptorArchive(dir)
        assertEquals(3, reloaded.skippedLines)
        assertEquals(1, reloaded.entries().size)
        assertTrue(reloaded.loadFailed)
    }

    @Test
    fun indexThatCouldNotBeReadIsSetAsideNotOverwritten() {
        DescriptorArchive(dir).recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        val index = File(dir, "index.tsv")
        index.appendText("broken line\n")
        val damaged = index.readText()

        val reloaded = DescriptorArchive(dir)
        assertTrue(reloaded.loadFailed)
        val update = reloaded.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        assertTrue(update.saved)
        assertTrue(update.indexSetAside)
        val bad = File(dir, "index.tsv.bad")
        assertEquals(bad, reloaded.badIndexFile)
        assertEquals(damaged, bad.readText())
        assertTrue(index.isFile)
        // The next save in this run does not move anything again.
        val again = reloaded.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1 + DAY)
        assertFalse(again.indexSetAside)
    }

    @Test
    fun secondDamagedIndexTakesTheNextFreeName() {
        File(dir, "index.tsv.bad").writeText("older copy\n")
        File(dir, "index.tsv").writeText("broken line\n")
        val archive = DescriptorArchive(dir)
        assertTrue(archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0).saved)
        assertEquals("older copy\n", File(dir, "index.tsv.bad").readText())
        assertEquals("broken line\n", File(dir, "index.tsv.bad.1").readText())
    }

    @Test
    fun noFreeSetAsideNameMeansNothingIsSaved() {
        File(dir, "index.tsv.bad").writeText("copy\n")
        for (n in 1..9) File(dir, "index.tsv.bad.$n").writeText("copy\n")
        File(dir, "index.tsv").writeText("broken line\n")
        val archive = DescriptorArchive(dir)
        assertFalse(archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0).saved)
        assertEquals("broken line\n", File(dir, "index.tsv").readText())
    }

    @Test
    fun textsTheIndexDoesNotNameAreKeptAfterALoadFailure() {
        val unnamed = File(dir, Fingerprint.sha256(other) + ".yaml")
        unnamed.writeText(other)
        File(dir, "index.tsv").writeText("broken line\n")
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 2, v2)), T1)
        assertEquals(1, archive.prune(T1 + DescriptorArchive.RETENTION_MS, oldestRawEventMs = null))
        assertTrue(unnamed.isFile)
        // The retired text also stays, because the set-aside index may name it.
        assertTrue(File(dir, Fingerprint.sha256(v1) + ".yaml").isFile)

        // A later run with a good index still keeps them while the set-aside index is there.
        val later = DescriptorArchive(dir)
        assertFalse(later.loadFailed)
        later.recordInstalled(listOf(InstalledDescriptor("null_cipher", 3, text("null_cipher", 3))), T1 + DAY)
        later.prune(T1 + DAY + DescriptorArchive.RETENTION_MS, oldestRawEventMs = null)
        assertTrue(unnamed.isFile)
    }

    @Test
    fun unreadableIndexIsAlsoALoadFailure() {
        File(dir, "index.tsv").mkdirs()
        val archive = DescriptorArchive(dir)
        assertTrue(archive.loadFailed)
    }

    @Test
    fun changedTextFileIsNotUsed() {
        val archive = DescriptorArchive(dir)
        archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, v1)), T0)
        File(dir, Fingerprint.sha256(v1) + ".yaml").writeText("id: null_cipher\nversion: 1\nkind: rate\n")
        assertNull(archive.descriptorText("null_cipher", 1, Fingerprint.sha256(v1)))
    }

    @Test
    fun tooLargeFileKeepsOnlyItsHash() {
        val archive = DescriptorArchive(dir)
        val big = text("null_cipher", 1) + "#" + "x".repeat(DescriptorArchive.MAX_TEXT_BYTES)
        val update = archive.recordInstalled(listOf(InstalledDescriptor("null_cipher", 1, big)), T0)
        assertEquals(1, update.tooLarge)
        assertEquals(Fingerprint.sha256(big), archive.provenance("null_cipher", 1)?.sha256)
        assertFalse(archive.entries().single().textStored)
        assertNull(archive.descriptorText("null_cipher", 1, Fingerprint.sha256(big)))
    }

    @Test
    fun invalidAndRepeatedInputsAreIgnored() {
        val archive = DescriptorArchive(dir)
        val update = archive.recordInstalled(
            listOf(
                InstalledDescriptor("Bad ID", 1, v1),
                InstalledDescriptor("null_cipher", 0, v1),
                InstalledDescriptor("null_cipher", 1, v1),
                InstalledDescriptor("null_cipher", 1, v1),
            ),
            T0,
        )
        assertEquals(1, update.added)
        assertEquals(1, archive.entries().size)
    }

    @Test
    fun provenanceRefusesABadHash() {
        assertFailsWith<IllegalArgumentException> { Provenance("a", 1, "ABC") }
        assertFailsWith<IllegalArgumentException> { Provenance("a", 0, null) }
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Fingerprint.sha256(ByteArray(0)),
        )
    }

    // ---- Installed descriptors -----------------------------------------------------------------

    @Test
    fun topLevelIdAndVersionAreRead() {
        assertEquals("null_cipher" to 1, InstalledDescriptors.parse(v1))
        assertNull(InstalledDescriptors.parse("id: a\nversion: 1\nid: b\n"))
        assertNull(InstalledDescriptors.parse("id: a\n"))
        assertNull(InstalledDescriptors.parse("id: a\nversion: 0\n"))
        assertNull(InstalledDescriptors.parse("  id: a\n  version: 1\n"))
    }

    @Test
    fun sourceFilesAreReadWithTheLoaderLimits() {
        val files = mapOf(
            "a.yaml" to v1,
            "b.txt" to other,
            "c.yaml" to "kind: signature\n",
            "d.yaml" to v2 + "#" + "x".repeat(DescriptorLoader.DEFAULT_MAX_FILE_BYTES),
        )
        val source = AnalyzerAssetSource {
            AnalyzerListing(
                files.map { (name, body) -> AnalyzerAsset("analyzers/$name", name) { body.byteInputStream() } },
            )
        }
        val listing = InstalledDescriptors.fromSource(source)
        assertEquals(listOf(InstalledDescriptor("null_cipher", 1, v1)), listing.descriptors)
        assertEquals(listOf("analyzers/c.yaml", "analyzers/d.yaml"), listing.skipped)

        val broken = AnalyzerAssetSource { throw IOException("no folder") }
        assertEquals(InstalledListing(emptyList(), listOf("analyzers")), InstalledDescriptors.fromSource(broken))
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
        const val T0 = 1_000L * DAY
        const val T1 = T0 + 30 * DAY
    }
}
