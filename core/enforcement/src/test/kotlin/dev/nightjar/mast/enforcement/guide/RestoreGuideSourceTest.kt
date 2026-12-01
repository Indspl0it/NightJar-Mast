package dev.nightjar.mast.enforcement.guide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.enforcement.backup.BackupPartitionList
import dev.nightjar.mast.enforcement.backup.BackupSet
import dev.nightjar.mast.enforcement.backup.BackupValidity
import dev.nightjar.mast.enforcement.backup.BackupValidityReader
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.Optional

class RestoreGuideSourceTest {
    private val asset = GuideTemplateReader { File("src/main/assets/restore-guide/guide.md").readText() }

    private val texts = GuideTexts(
        reasons = mapOf(
            "missing" to "No backup exists.",
            "build_changed" to "The build changed.",
            "unreadable" to "Cannot read the backup state.",
            RestoreGuideSource.REASON_NOT_AVAILABLE to "Not available.",
        ),
        unknownReason = "No valid backup.",
        backupLink = "Make a backup",
        notValid = "Not valid",
    )

    private val partitions = BackupPartitionList { listOf("modemst1", "modemst2") }

    private val set = BackupSet(
        modemBuild = "MPSS.TEST.1.0",
        tsMs = 1_700_000_000_000,
        items = listOf(
            BackupManifest(
                partition = "modemst1",
                sha256 = "b".repeat(64),
                sizeBytes = 1_024,
                tsMs = 1_700_000_000_000,
                location = "/files/backup/1/modemst1.img",
            ),
        ),
    )

    private fun source(reader: BackupValidityReader, template: GuideTemplateReader = asset) =
        RestoreGuideSource(template, texts, Optional.of(reader), Optional.of(partitions))

    private fun sourceWithoutReader() =
        RestoreGuideSource(asset, texts, Optional.empty(), Optional.of(partitions))

    private suspend fun RestoreGuideSource.guide(): RestoreGuide =
        (load() as RestoreGuideState.Ready).guide

    @Test
    fun aValidBackupGivesTheFilledGuide() = runTest {
        val guide = source(BackupValidityReader { BackupValidity.Valid(set) }).guide()
        assertThat(guide.backupMissing).isFalse()
        assertThat(guide.markdown).contains("fastboot flash modemst1 modemst1.img")
    }

    @Test
    fun eachInvalidStateGivesTheNoBackupGuideWithItsReason() = runTest {
        val cases = mapOf<BackupValidity, String>(
            BackupValidity.Missing to "No backup exists.",
            BackupValidity.BuildChanged("OLD.BUILD") to "The build changed.",
            BackupValidity.Incomplete("modemst2") to "No valid backup.",
        )
        for ((state, sentence) in cases) {
            val guide = source(BackupValidityReader { state }).guide()
            assertThat(guide.backupMissing).isTrue()
            assertThat(guide.markdown).contains(sentence)
            assertThat(guide.markdown).doesNotContain("OLD.BUILD")
        }
    }

    @Test
    fun aFailingReaderCountsAsUnreadableNeverAsValid() = runTest {
        val guide = source(BackupValidityReader { throw IOException("database locked") }).guide()
        assertThat(guide.backupMissing).isTrue()
        assertThat(guide.markdown).contains("Cannot read the backup state.")
    }

    @Test
    fun noReaderInThisBuildGivesTheNoBackupGuide() = runTest {
        val guide = sourceWithoutReader().guide()
        assertThat(guide.backupMissing).isTrue()
        assertThat(guide.markdown).contains("Not available.")
    }

    @Test
    fun aMissingTemplateGivesLoadFailed() = runTest {
        val valid = BackupValidityReader { BackupValidity.Valid(set) }
        val state = source(valid, GuideTemplateReader { throw IOException("no asset") }).load()
        assertThat(state).isEqualTo(RestoreGuideState.LoadFailed)
    }
}
