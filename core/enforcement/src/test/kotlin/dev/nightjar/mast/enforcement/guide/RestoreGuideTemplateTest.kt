package dev.nightjar.mast.enforcement.guide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.enforcement.backup.BackupSet
import org.junit.Test
import java.io.File

class RestoreGuideTemplateTest {
    // A Windows checkout can give the file Windows line ends. The tests start from Unix line ends,
    // so the line-end test really compares the two forms.
    private val template = File("src/main/assets/restore-guide/guide.md").readText().replace("\r\n", "\n")

    private val texts = GuideTexts(
        reasons = mapOf("missing" to "No backup exists.", "build_changed" to "The build changed."),
        unknownReason = "No valid backup.",
        backupLink = "Make a backup",
        notValid = "Not valid",
    )

    private val hashA = "a".repeat(64)
    private val hashB = "0123456789abcdef".repeat(4)

    private fun manifest(partition: String, sha: String, location: String) = BackupManifest(
        partition = partition,
        sha256 = sha,
        sizeBytes = 2_097_152,
        tsMs = 1_700_000_000_000,
        location = location,
        modemBuild = "MPSS.TEST.1.0",
        verifiedMs = 1_700_000_000_000,
    )

    private val valid = GuideBackup.Valid(
        BackupSet(
            modemBuild = "MPSS.TEST.1.0",
            tsMs = 1_700_000_000_000,
            items = listOf(
                manifest("modemst1", hashA, "/data/user/0/app/files/backup/1/modemst1.img"),
                manifest("modemst2", hashB, "/data/user/0/app/files/backup/1/modemst2.img"),
            ),
        ),
    )

    @Test
    fun aValidBackupFillsInEachPartitionFileAndHash() {
        val guide = RestoreGuideTemplate.render(template, valid, texts)

        assertThat(guide.backupMissing).isFalse()
        assertThat(guide.unresolved).isEmpty()
        assertThat(guide.markdown).contains("| `modemst1` | `modemst1.img` | 2097152 | `$hashA` |")
        assertThat(guide.markdown).contains("fastboot flash modemst2 modemst2.img")
        assertThat(guide.markdown).contains("`sha256sum modemst1.img` must show `$hashA`")
        assertThat(guide.markdown).contains("Modem build: `MPSS.TEST.1.0`")
        assertThat(guide.markdown).contains("Backup date (UTC): 2023-11-14 22:13")
        assertThat(guide.markdown).contains("Partitions: 2")
        assertThat(guide.markdown).doesNotContain("No backup")
        assertThat(guide.markdown).doesNotContain("<!--")
        assertThat(guide.markdown).doesNotContain("{{")
    }

    @Test
    fun withoutABackupTheGuideSaysSoFirstAndLinksToTheBackupFlow() {
        val guide = RestoreGuideTemplate.render(template, GuideBackup.None("missing", listOf("modemst1")), texts)

        assertThat(guide.backupMissing).isTrue()
        assertThat(guide.unresolved).isEmpty()
        val lines = guide.markdown.lines().filter { it.isNotBlank() }
        assertThat(lines[0]).isEqualTo("# Restore the modem partitions")
        assertThat(lines[1]).isEqualTo("## No backup")
        assertThat(lines[2]).contains("No backup exists.")
        assertThat(guide.markdown).contains("[Make a backup](${RestoreGuideTemplate.BACKUP_LINK_TARGET})")
        assertThat(guide.markdown).contains("fastboot flash <partition> <file>")
        assertThat(guide.markdown).doesNotContain("## Your backup")
        assertThat(guide.markdown).doesNotContain("<!--")
    }

    @Test
    fun anUnknownReasonUsesTheGeneralSentence() {
        val guide = RestoreGuideTemplate.render(template, GuideBackup.None("new_reason", emptyList()), texts)
        assertThat(guide.markdown).contains("No valid backup.")
    }

    @Test
    fun badManifestValuesNeverReachTheCommands() {
        val bad = GuideBackup.Valid(
            BackupSet(
                modemBuild = "`; rm -rf /`\n[x](y)",
                tsMs = 0,
                items = listOf(manifest("modem; reboot", hashA, "/files/a b;c.img")),
            ),
        )
        val guide = RestoreGuideTemplate.render(template, bad, texts)

        assertThat(guide.markdown).contains("fastboot flash Not valid Not valid")
        assertThat(guide.markdown).doesNotContain("modem; reboot")
        assertThat(guide.markdown).doesNotContain("a b;c.img")
        assertThat(guide.markdown).doesNotContain("[x](y)")
        assertThat(guide.markdown).contains("Backup date (UTC): Not valid")
        assertThat(guide.markdown).contains("Modem build: `rm -rf /xy`")
    }

    @Test
    fun aLinkLabelCannotBreakTheLink() {
        val guide = RestoreGuideTemplate.render(
            template,
            GuideBackup.None("missing", emptyList()),
            texts.copy(backupLink = "Back[up](evil)"),
        )
        assertThat(guide.markdown).contains("[Back\\[up\\](evil)](${RestoreGuideTemplate.BACKUP_LINK_TARGET})")
    }

    @Test
    fun anUnknownValueIsReportedAndLeftVisible() {
        val guide = RestoreGuideTemplate.render("# T\n{{nothing}}\n", valid, texts)
        assertThat(guide.unresolved).containsExactly("nothing")
        assertThat(guide.markdown).contains("{{nothing}}")
    }

    @Test
    fun windowsLineEndsGiveTheSameGuide() {
        val crlf = RestoreGuideTemplate.render(template.replace("\n", "\r\n"), valid, texts)
        assertThat(crlf).isEqualTo(RestoreGuideTemplate.render(template, valid, texts))
    }

    @Test
    fun theBundledGuideKeepsTheSafetySections() {
        for (heading in listOf("## Step 1: Check the files", "## EDL notes", "## What this guide cannot do")) {
            assertThat(template).contains(heading)
        }
        assertThat(template).contains("cannot make emergency calls")
        assertThat(template).doesNotContain(";")
    }
}
