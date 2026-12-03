package dev.nightjar.mast.enforcement.guide

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.enforcement.backup.BackupSet
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * What the guide knows about the backup.
 */
sealed interface GuideBackup {
    /**
     * A valid backup of the current modem build.
     *
     * @property set the backup, with one manifest for each partition.
     */
    data class Valid(val set: BackupSet) : GuideBackup

    /**
     * No valid backup.
     *
     * @property reason the stable reason key: `missing`, `build_changed`, `build_unknown`,
     *   `incomplete`, `no_partitions`, `unreadable` or `not_available`.
     * @property partitions the partitions that the device profile lists, or empty when not known.
     */
    data class None(val reason: String, val partitions: List<String>) : GuideBackup
}

/**
 * The texts that the app puts into the guide, in the user language.
 *
 * @property reasons the sentence for each reason key of [GuideBackup.None].
 * @property unknownReason the sentence for a reason key with no entry in [reasons].
 * @property backupLink the text of the link to the backup flow.
 * @property notValid the text for a value from the manifest that is not valid.
 */
data class GuideTexts(
    val reasons: Map<String, String>,
    val unknownReason: String,
    val backupLink: String,
    val notValid: String,
)

/**
 * The guide, ready to show.
 *
 * @property markdown the filled-in guide, with no template marker left.
 * @property backupMissing true when no valid backup exists. The guide then says so first.
 * @property unresolved names of `{{...}}` values that the template has but the renderer does not
 *   know. Empty for the bundled guide; a test checks it.
 */
data class RestoreGuide(val markdown: String, val backupMissing: Boolean, val unresolved: Set<String>)

/**
 * Fills the restore guide template (`assets/restore-guide/guide.md`) from the backup manifest.
 *
 * Template markers:
 * - `{{name}}`: a value. Values for the whole guide: `no_backup_reason`, `backup_link`,
 *   `modem_build`, `backup_date`, `partition_count`. Values in an `each:partition` part:
 *   `partition`, `file`, `size`, `sha256`.
 * - `<!--if:KEY-->` ... `<!--end:KEY-->` (with the usual space after `<!--` and before `-->`):
 *   the part shows only when KEY is true. Keys: `no_backup`, `has_backup`.
 * - `<!--each:partition-->` ... `<!--end:partition-->`: the part repeats for each partition.
 *
 * Every value from the manifest is checked before it goes into the text. A partition name, file
 * name or hash that is not valid shows as [GuideTexts.notValid], so a bad manifest can never put
 * other commands or Markdown into the guide. The renderer reads no file and has no Android type,
 * so the docs build and the tests can use it as it is.
 */
object RestoreGuideTemplate {
    /** The asset path of the template. */
    const val ASSET_PATH: String = "restore-guide/guide.md"

    /** The link target of the backup flow. The host screen opens the backup flow for it. */
    const val BACKUP_LINK_TARGET: String = "nightjar-action:backup"

    private val PARTITION = Regex("[a-z0-9_]{1,64}")
    private val FILE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    // The manifest checks the hash too; the guide checks it again before it shows it.
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val HEADER = Regex("""\A\s*<!--.*?-->\s*""", RegexOption.DOT_MATCHES_ALL)
    private val CONDITION = Regex(
        """[ \t]*<!--\s*if:([a-z_]+)\s*-->[ \t]*\n?(.*?)[ \t]*<!--\s*end:\1\s*-->[ \t]*\n?""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val EACH = Regex(
        """[ \t]*<!--\s*each:partition\s*-->[ \t]*\n?(.*?)[ \t]*<!--\s*end:partition\s*-->[ \t]*\n?""",
        RegexOption.DOT_MATCHES_ALL,
    )
    // A name can hold digits after its first letter, for example `sha256`.
    private val VALUE = Regex("""\{\{([a-z][a-z0-9_]*)\}\}""")
    private val BLANK_LINES = Regex("\n{3,}")
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)
    private const val MAX_BUILD_CHARS = 64

    /** Fills [template] for [backup] with [texts]. */
    fun render(template: String, backup: GuideBackup, texts: GuideTexts): RestoreGuide {
        val missing = backup is GuideBackup.None
        val flags = mapOf("no_backup" to missing, "has_backup" to !missing)
        var text = template.replace("\r\n", "\n").replace(HEADER, "")
        text = CONDITION.replace(text) { match ->
            if (flags[match.groupValues[1]] == true) match.groupValues[2] else ""
        }
        val rows = rowsOf(backup, texts)
        text = EACH.replace(text) { match ->
            rows.joinToString("") { row -> fill(match.groupValues[1], row) }
        }
        val unresolved = mutableSetOf<String>()
        val values = globals(backup, texts)
        text = VALUE.replace(text) { match ->
            val name = match.groupValues[1]
            values[name] ?: match.value.also { unresolved += name }
        }
        val markdown = text.replace(BLANK_LINES, "\n\n").trim() + "\n"
        return RestoreGuide(markdown, missing, unresolved)
    }

    private fun fill(part: String, row: Map<String, String>): String =
        VALUE.replace(part) { match -> row[match.groupValues[1]] ?: match.value }

    private fun rowsOf(backup: GuideBackup, texts: GuideTexts): List<Map<String, String>> = when (backup) {
        is GuideBackup.Valid -> backup.set.items.map { manifest -> row(manifest, texts) }
        // Without a backup the steps show the general command, not a row per partition.
        is GuideBackup.None -> emptyList()
    }

    private fun row(manifest: BackupManifest, texts: GuideTexts): Map<String, String> {
        val partition = manifest.partition.takeIf { PARTITION.matches(it) }
        val file = manifest.location.substringAfterLast('/').substringAfterLast('\\')
            .takeIf { FILE_NAME.matches(it) && it != "." && it != ".." }
        return mapOf(
            "partition" to (partition ?: texts.notValid),
            "file" to (file ?: texts.notValid),
            "size" to if (manifest.sizeBytes >= 0) manifest.sizeBytes.toString() else texts.notValid,
            "sha256" to (manifest.sha256.takeIf { SHA256.matches(it) } ?: texts.notValid),
        )
    }

    private fun globals(backup: GuideBackup, texts: GuideTexts): Map<String, String> = when (backup) {
        is GuideBackup.Valid -> mapOf(
            "no_backup_reason" to "",
            "backup_link" to link(texts),
            "modem_build" to (cleanBuild(backup.set.modemBuild) ?: texts.notValid),
            "backup_date" to date(backup.set.tsMs, texts),
            "partition_count" to backup.set.items.size.toString(),
        )
        is GuideBackup.None -> mapOf(
            "no_backup_reason" to (texts.reasons[backup.reason] ?: texts.unknownReason),
            "backup_link" to link(texts),
            "modem_build" to texts.notValid,
            "backup_date" to texts.notValid,
            "partition_count" to backup.partitions.count { PARTITION.matches(it) }.toString(),
        )
    }

    private fun link(texts: GuideTexts): String = "[${escape(texts.backupLink)}]($BACKUP_LINK_TARGET)"

    private fun date(tsMs: Long, texts: GuideTexts): String =
        if (tsMs <= 0L) texts.notValid else DATE.format(Instant.ofEpochMilli(tsMs))

    /** The build text without control or Markdown characters, or null when nothing is left. */
    private fun cleanBuild(build: String): String? =
        build.filter { it.isLetterOrDigit() || it in "._-:/ " }
            .trim()
            .take(MAX_BUILD_CHARS)
            .takeIf { it.isNotEmpty() }

    /** [text] with the Markdown characters that can break a link label escaped. */
    private fun escape(text: String): String =
        text.filterNot { it.isISOControl() }.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
}
