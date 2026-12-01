package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.dal.api.model.CommandOutcome

/**
 * The backup status that the bridge answers to [BridgeCommands.startBackup] and
 * [BridgeCommands.backupStatus]: the progress of the backup job and the backup that opens the
 * guarded writer's gate for the current modem build.
 *
 * @property job The running or the last backup job.
 * @property backup The newest backup that opens the gate, or null when none does.
 * @property noBackupReason Why no backup opens the gate: [REASON_BUILD_UNKNOWN],
 *   [REASON_NO_VALID_BACKUP] or another short key. Empty when [backup] is set.
 */
data class BridgeBackupStatus(val job: Job, val backup: Backup?, val noBackupReason: String) {

    /** The phase of the backup job. */
    enum class Phase {
        /** No job since the bridge started. */
        IDLE,

        /** A job runs. */
        RUNNING,

        /** The last job made a complete backup. */
        DONE,

        /** The last job failed. It left no backup. */
        FAILED,
    }

    /**
     * The running or the last backup job.
     *
     * @property phase The phase.
     * @property totalPartitions The partitions in the plan, 0 before the plan is done.
     * @property donePartitions The partitions copied and checked.
     * @property totalBytes The planned bytes to read, 0 before the plan is done.
     * @property doneBytes The bytes read, at most [totalBytes].
     * @property limitMs The time limit of the job, 0 before the plan is done.
     * @property elapsedMs The run time of the job.
     * @property startedUnixMs The start of the job, Unix time in ms.
     * @property errorCode Why the job failed, for example [ERROR_TIMEOUT]. Empty unless failed.
     */
    data class Job(
        val phase: Phase,
        val totalPartitions: Int,
        val donePartitions: Int,
        val totalBytes: Long,
        val doneBytes: Long,
        val limitMs: Long,
        val elapsedMs: Long,
        val startedUnixMs: Long,
        val errorCode: String,
    )

    /**
     * A backup in the bridge backup folder that opens the guarded writer's gate.
     *
     * @property manifestSha256 The SHA-256 of its `manifest.json`, as 64 lower-case hexadecimal
     *   characters. A write request names the backup with this value.
     * @property tsUnixMs The time of the backup.
     * @property modemBuild The modem build of the backup.
     * @property folder The folder name in the bridge backup folder.
     * @property entries One entry per partition, in the order of the manifest.
     */
    data class Backup(
        val manifestSha256: String,
        val tsUnixMs: Long,
        val modemBuild: String,
        val folder: String,
        val entries: List<Entry>,
    ) {
        /** The location of the copy of [partition] in the bridge backup folder. */
        fun locationOf(partition: String): String = "$folder/$partition.img"
    }

    /**
     * One partition of a [Backup].
     *
     * @property partition The partition name.
     * @property sizeBytes The size of the copy.
     * @property sha256 The SHA-256 of the copy, as 64 lower-case hexadecimal characters.
     */
    data class Entry(val partition: String, val sizeBytes: Long, val sha256: String)

    companion object {
        /** The modem did not report its build, so no backup can match it. */
        const val REASON_BUILD_UNKNOWN: String = "modem_build_unknown"

        /** No backup folder holds a backup that opens the gate for the current build. */
        const val REASON_NO_VALID_BACKUP: String = "no_valid_backup"

        /** The job passed its time limit. */
        const val ERROR_TIMEOUT: String = "backup_timeout"

        /** The storage did not have room for the backup. */
        const val ERROR_NO_SPACE: String = "no_space"

        private const val VERSION = 1
        private const val SHA256_BYTES = 32

        /**
         * The status in the payload of a successful outcome, or null for any other outcome or for
         * a payload that does not follow the bridge layout. It never throws.
         */
        fun of(outcome: CommandOutcome): BridgeBackupStatus? =
            if (outcome is CommandOutcome.Success) parse(outcome.payload) else null

        /**
         * Reads the bridge status payload: little-endian numbers, text as a one-byte length and
         * UTF-8 bytes. Returns null for a payload that is short, has another version, an unknown
         * phase, a negative number or bytes after the end.
         */
        fun parse(payload: ByteArray): BridgeBackupStatus? {
            val reader = Reader(payload)
            return try {
                if (reader.u8() != VERSION) return null
                val phase = Phase.entries.getOrNull(reader.u8()) ?: return null
                val job = Job(
                    phase = phase,
                    totalPartitions = reader.u32(),
                    donePartitions = reader.u32(),
                    totalBytes = reader.u64(),
                    doneBytes = reader.u64(),
                    limitMs = reader.u64(),
                    elapsedMs = reader.u64(),
                    startedUnixMs = reader.u64(),
                    errorCode = reader.text(),
                )
                val status = when (reader.u8()) {
                    1 -> {
                        val digest = reader.hex(SHA256_BYTES)
                        val ts = reader.u64()
                        val build = reader.text()
                        val folder = reader.text()
                        val entries = List(reader.u8()) {
                            Entry(partition = reader.text(), sizeBytes = reader.u64(), sha256 = reader.hex(SHA256_BYTES))
                        }
                        BridgeBackupStatus(job, Backup(digest, ts, build, folder, entries), "")
                    }
                    0 -> BridgeBackupStatus(job, null, reader.text())
                    else -> return null
                }
                if (!reader.atEnd()) return null
                status
            } catch (_: MalformedPayload) {
                null
            }
        }
    }

    private class MalformedPayload : Exception()

    /** Reads the payload from the start. Every read past the end throws [MalformedPayload]. */
    private class Reader(private val bytes: ByteArray) {
        private var at = 0

        fun atEnd(): Boolean = at == bytes.size

        private fun take(count: Int): Int {
            if (count < 0 || count > bytes.size - at) throw MalformedPayload()
            val start = at
            at += count
            return start
        }

        fun u8(): Int = bytes[take(1)].toInt() and 0xFF

        fun u32(): Int {
            val start = take(4)
            var value = 0L
            for (i in 3 downTo 0) value = (value shl 8) or (bytes[start + i].toLong() and 0xFF)
            if (value > Int.MAX_VALUE) throw MalformedPayload()
            return value.toInt()
        }

        fun u64(): Long {
            val start = take(8)
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (bytes[start + i].toLong() and 0xFF)
            // A value with the top bit set does not fit a Long; no real count or time is that large.
            if (value < 0L) throw MalformedPayload()
            return value
        }

        fun text(): String {
            val length = u8()
            val start = take(length)
            val slice = bytes.copyOfRange(start, start + length)
            // Control characters never occur in codes, builds or names.
            if (slice.any { it in 0x00..0x1F || it.toInt() == 0x7F }) throw MalformedPayload()
            return String(slice, Charsets.UTF_8)
        }

        fun hex(count: Int): String {
            val start = take(count)
            return buildString(count * 2) {
                for (i in start until start + count) {
                    val b = bytes[i].toInt() and 0xFF
                    append(HEX[b ushr 4])
                    append(HEX[b and 0x0F])
                }
            }
        }

        private companion object {
            const val HEX = "0123456789abcdef"
        }
    }
}
