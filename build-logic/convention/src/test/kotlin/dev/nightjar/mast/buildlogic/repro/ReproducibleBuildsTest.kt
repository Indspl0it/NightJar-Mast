package dev.nightjar.mast.buildlogic.repro

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReproducibleBuildsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parseEpochAcceptsWholeNumbersAndTrimsThem() {
        assertThat(parseEpoch("1700000000")).isEqualTo("1700000000")
        assertThat(parseEpoch(" 1700000000\n")).isEqualTo("1700000000")
        assertThat(parseEpoch("0")).isEqualTo("0")
    }

    @Test
    fun parseEpochRejectsEverythingElse() {
        assertThat(parseEpoch(null)).isNull()
        assertThat(parseEpoch("")).isNull()
        assertThat(parseEpoch("   ")).isNull()
        assertThat(parseEpoch("-5")).isNull()
        assertThat(parseEpoch("12.5")).isNull()
        assertThat(parseEpoch("abc")).isNull()
        assertThat(parseEpoch("1".repeat(13))).isNull()
    }

    @Test
    fun buildFolderNameMapsProjectPathsToFlatNames() {
        assertThat(buildFolderName(":")).isEqualTo("_root")
        assertThat(buildFolderName(":app")).isEqualTo("app")
        assertThat(buildFolderName(":core:api")).isEqualTo("core.api")
        assertThat(buildFolderName(":core:api:ui")).isEqualTo("core.api.ui")
    }

    @Test
    fun compareAcceptsIdenticalApks() {
        val a = apk("run-1", listOf("a" to "1", "b" to "2"))
        val b = apk("run-2", listOf("a" to "1", "b" to "2"))

        assertThat(VerifyReproducibleTask.compare(mapOf("app" to a), mapOf("app" to b))).isEmpty()
    }

    @Test
    fun compareNamesTheEntryWhoseContentDiffers() {
        val a = apk("run-1", listOf("a" to "1", "b" to "2"))
        val b = apk("run-2", listOf("a" to "1", "b" to "3"))

        val problems = VerifyReproducibleTask.compare(mapOf("app" to a), mapOf("app" to b))

        assertThat(problems).hasSize(1)
        assertThat(problems.single()).contains("app differs")
        assertThat(problems.single()).contains("b content differs")
    }

    @Test
    fun compareReportsDifferentEntryOrder() {
        val a = apk("run-1", listOf("a" to "1", "b" to "2"))
        val b = apk("run-2", listOf("b" to "2", "a" to "1"))

        val problems = VerifyReproducibleTask.compare(mapOf("app" to a), mapOf("app" to b))

        assertThat(problems.single()).contains("entry order or names differ")
    }

    @Test
    fun compareReportsAnApkThatExistsInOneBuildOnly() {
        val a = apk("run-1", listOf("a" to "1"))

        assertThat(VerifyReproducibleTask.compare(mapOf("app" to a), emptyMap()))
            .containsExactly("app exists only in the first build.")
        assertThat(VerifyReproducibleTask.compare(emptyMap(), mapOf("app" to a)))
            .containsExactly("app exists only in the second build.")
    }

    @Test
    fun apkFilesFindsOnlyApksInTheOutputsFolder() {
        val run = folder.newFolder("run")
        val apk = File(run, "app/outputs/apk/release/app.apk").apply {
            parentFile.mkdirs()
            writeText("x")
        }
        File(run, "app/intermediates/other.apk").apply {
            parentFile.mkdirs()
            writeText("x")
        }
        File(run, "app/outputs/apk/release/output.json").writeText("{}")

        val found = VerifyReproducibleTask.apkFiles(run)

        assertThat(found.keys).containsExactly("app/outputs/apk/release/app.apk")
        assertThat(found.getValue("app/outputs/apk/release/app.apk")).isEqualTo(apk)
    }

    @Test
    fun sha256OfAKnownFileMatchesTheKnownDigest() {
        val file = folder.newFile("abc.txt").apply { writeText("abc") }

        assertThat(VerifyReproducibleTask.sha256(file))
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    }

    /** Writes a zip with fixed entry timestamps, so equal inputs give equal bytes. */
    private fun apk(run: String, entries: List<Pair<String, String>>): File {
        val file = File(folder.root, "$run/outputs/apk/release/app.apk").apply { parentFile.mkdirs() }
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (entry, text) ->
                zip.putNextEntry(ZipEntry(entry).apply { time = FIXED_TIME })
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private companion object {
        const val FIXED_TIME = 315_532_800_000L
    }
}
