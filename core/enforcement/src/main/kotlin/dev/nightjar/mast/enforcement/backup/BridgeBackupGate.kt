package dev.nightjar.mast.enforcement.backup

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.store.BackupManifestStore
import kotlinx.coroutines.CancellationException

/**
 * The backup state of the partition backups that the root bridge made.
 *
 * The bridge copies every partition of the device profile backup list into one folder
 * `backup/<time>/` and writes `manifest.json` there. The app records one [BackupManifest] row per
 * partition, with the location `bridge:<time>/<partition>.img`. The state says whether the newest
 * complete backup is for the current modem build.
 *
 * Validity, in order:
 * - The profile lists no partition: [BackupValidity.NoPartitions].
 * - The bridge does not report the modem build now: [BackupValidity.BuildUnknown].
 * - The rows cannot be read: [BackupValidity.Unreadable].
 * - No bridge row: [BackupValidity.Missing].
 * - No folder has a verified row for every listed partition: [BackupValidity.Incomplete].
 * - The newest complete folder names another modem build: [BackupValidity.BuildChanged].
 * - Otherwise [BackupValidity.Valid] for the newest complete folder.
 *
 * @param build The modem build ID (`EXT_BUILD_ID`) as the bridge reads it, or null when unknown.
 */
class BridgeBackupGate(
    private val partitions: BackupPartitionList,
    private val store: BackupManifestStore,
    private val build: suspend () -> String?,
) : BackupValidityReader {

    override suspend fun validity(): BackupValidity = check().validity

    private class Checked(val validity: BackupValidity)

    @Suppress("ReturnCount")
    private suspend fun check(): Checked {
        val names = safe { partitions.partitions() }.orEmpty()
        if (names.isEmpty()) return Checked(BackupValidity.NoPartitions)
        val current = safe { build() }?.let(BridgeManifestText::normalizeBuild)
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_BUILD_CHARS }
            ?: return Checked(BackupValidity.BuildUnknown)
        val rows = safe { store.list() } ?: return Checked(BackupValidity.Unreadable)
        val folders = rows.mapNotNull { row -> folderOf(row)?.let { it to row } }
            .groupBy({ it.first }, { it.second })
        if (folders.isEmpty()) return Checked(BackupValidity.Missing)
        if (names.toSet().size != names.size) return Checked(BackupValidity.Incomplete(names.first()))
        val newestFirst = folders.keys.sortedWith(compareByDescending<String> { tsOf(it) }.thenByDescending { attemptOf(it) })
        for (folder in newestFirst) {
            val rows = folders.getValue(folder)
            // The bridge only opens the newest complete backup; an incomplete folder is skipped.
            val items = names.map { name -> rowOf(folder, name, rows)?.takeIf { it.verifiedMs != null } }
            if (items.any { it == null }) continue
            val set = items.filterNotNull()
            val other = set.firstNotNullOfOrNull { row ->
                row.modemBuild?.let(BridgeManifestText::normalizeBuild)?.takeIf { it.isNotEmpty() && it != current }
            }
            if (other != null) return Checked(BackupValidity.BuildChanged(other))
            if (set.any { !BridgeManifestText.isValidItem(it) }) return Checked(BackupValidity.Incomplete(names.first()))
            return Checked(BackupValidity.Valid(BackupSet(current, tsOf(folder).toLong(), set)))
        }
        val newest = newestFirst.first()
        val gap = names.firstOrNull { name -> rowOf(newest, name, folders.getValue(newest))?.verifiedMs == null }
        return Checked(BackupValidity.Incomplete(gap ?: names.first()))
    }

    private fun rowOf(folder: String, name: String, rows: List<BackupManifest>): BackupManifest? =
        rows.filter { it.partition == name && it.location == "$LOCATION_PREFIX$folder/$name$IMAGE_SUFFIX" }
            .maxByOrNull { it.id }

    private inline fun <T> safe(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }

    companion object {
        /** The location prefix of a backup copy that the bridge keeps. */
        const val LOCATION_PREFIX: String = "bridge:"

        /** The file name suffix of a partition copy in a bridge backup folder. */
        const val IMAGE_SUFFIX: String = ".img"

        /** The longest modem build that the bridge keeps in a manifest. */
        const val MAX_BUILD_CHARS: Int = 128

        private const val MAX_FOLDER_CHARS = 32

        /**
         * A bridge backup folder name: the backup time in milliseconds as decimal text, and a
         * `-<attempt>` suffix when a folder of the same time already existed.
         */
        private val FOLDER = Regex("^(0|[1-9][0-9]{0,18})(-[1-9][0-9]{0,8})?$")

        /**
         * The backup folder of a bridge row, or null for a row that the app copied itself or a
         * location that does not have the form `bridge:<folder>/<partition>.img`.
         */
        fun folderOf(row: BackupManifest): String? {
            if (!row.location.startsWith(LOCATION_PREFIX)) return null
            val rest = row.location.removePrefix(LOCATION_PREFIX)
            val folder = rest.substringBefore('/', missingDelimiterValue = "")
            if (folder.length > MAX_FOLDER_CHARS || !FOLDER.matches(folder)) return null
            folder.substringBefore('-').toLongOrNull() ?: return null
            return folder.takeIf { rest == "$folder/${row.partition}$IMAGE_SUFFIX" }
        }

        /** The backup time of [folder]: the manifest `ts_unix_ms`. [folder] passed [folderOf]. */
        internal fun tsOf(folder: String): Long = folder.substringBefore('-').toLong()

        /** The attempt number of [folder], 0 when it has none. */
        private fun attemptOf(folder: String): Int = folder.substringAfter('-', missingDelimiterValue = "0").toInt()
    }
}

/** The rules of the bridge backup manifest that the app checks on its rows. */
object BridgeManifestText {
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    /** The build ID without padding: white space and NUL characters at both ends go, as in the bridge. */
    fun normalizeBuild(id: String): String = id.trim { it.isWhitespace() || it == '\u0000' }

    /** True when [item] has a size and a SHA-256 that a bridge manifest can hold. */
    fun isValidItem(item: BackupManifest): Boolean = item.sizeBytes >= 0 && SHA256_HEX.matches(item.sha256)
}
