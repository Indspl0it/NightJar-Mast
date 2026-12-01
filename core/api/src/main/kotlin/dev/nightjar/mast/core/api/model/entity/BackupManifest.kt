package dev.nightjar.mast.core.api.model.entity

/**
 * One backup of a modem partition, taken before any write.
 *
 * @property id The database ID of the backup, or 0 before the store assigns one.
 * @property partition The name of the partition.
 * @property sha256 The SHA-256 of the backup, as 64 lower-case hexadecimal characters.
 * @property sizeBytes The size of the backup in bytes.
 * @property tsMs When the backup was taken, in UTC epoch milliseconds.
 * @property location Where the backup file is.
 * @property modemBuild The modem firmware build, or null when not known.
 * @property verifiedMs When the backup was last read and its hash checked, or null.
 * @property exportedMs When the user last exported the backup, or null.
 * @since apiLevel 1
 */
public data class BackupManifest(
    public val id: Long = 0,
    public val partition: String,
    public val sha256: String,
    public val sizeBytes: Long,
    public val tsMs: Long,
    public val location: String,
    public val modemBuild: String? = null,
    public val verifiedMs: Long? = null,
    public val exportedMs: Long? = null,
) {
    init {
        require(partition.isNotEmpty()) { "A backup needs a partition name." }
        require(SHA256_PATTERN.matches(sha256)) { "A backup hash must be 64 lower-case hexadecimal characters." }
        require(sizeBytes >= 0) { "A backup size cannot be negative: $sizeBytes" }
        require(location.isNotEmpty()) { "A backup needs a location." }
    }

    private companion object {
        val SHA256_PATTERN: Regex = Regex("[0-9a-f]{64}")
    }
}
