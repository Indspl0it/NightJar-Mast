package dev.nightjar.mast.enforcement.backup

import dev.nightjar.mast.core.api.model.entity.BackupManifest

/**
 * One complete backup: one verified manifest for every partition of the profile, all from the same
 * run and for the same modem build.
 *
 * @property modemBuild The modem build of the backup.
 * @property tsMs The time of the run.
 * @property items The manifests, in the order of the profile partition list.
 */
data class BackupSet(val modemBuild: String, val tsMs: Long, val items: List<BackupManifest>)

/** Whether a valid backup exists for a modem settings write now. Only [Valid] lets a write start. */
sealed interface BackupValidity {
    /** The stable reason key for the abort reason and the screen text. Empty for [Valid]. */
    val reason: String

    data class Valid(val set: BackupSet) : BackupValidity {
        override val reason: String get() = ""
    }

    /** No backup exists. */
    data object Missing : BackupValidity {
        override val reason: String = "missing"
    }

    /** The modem build is not known, so no backup can be matched to it. */
    data object BuildUnknown : BackupValidity {
        override val reason: String = "build_unknown"
    }

    /**
     * The modem build changed (for example after a system update). The old backup stays, but it is
     * not valid for the new build.
     */
    data class BuildChanged(val backupBuild: String?) : BackupValidity {
        override val reason: String get() = "build_changed"
    }

    /** A backup exists, but it misses a partition, is not verified or its file is gone. */
    data class Incomplete(val partition: String) : BackupValidity {
        override val reason: String get() = "incomplete"
    }

    /** The device profile lists no partition to back up, so no backup can be valid. */
    data object NoPartitions : BackupValidity {
        override val reason: String = "no_partitions"
    }

    /** The backup state could not be read. */
    data object Unreadable : BackupValidity {
        override val reason: String = "unreadable"
    }
}

/** Why a backup run stopped. Each key has a text in `strings_enforcement_backup.xml`. */
enum class BackupFailure(val key: String) {
    BUILD_UNKNOWN("build_unknown"),
    NO_PARTITIONS("no_partitions"),
    BAD_PARTITION_NAME("bad_partition_name"),
    SIZE_UNKNOWN("size_unknown"),
    SPACE_UNKNOWN("space_unknown"),
    LOW_SPACE("low_space"),
    FOLDER_FAILED("folder_failed"),
    READ_FAILED("read_failed"),
    OUTSIDE_PRIVATE_STORAGE("outside_private_storage"),
    HASH_MISMATCH("hash_mismatch"),
    STORE_FAILED("store_failed"),
}

/** The state of the backup flow, for the screens. */
sealed interface BackupFlowState {
    /** No run since the app started. */
    data object Idle : BackupFlowState

    /**
     * A run is copying partition [index] (from 0) of [total].
     *
     * @property partition The partition being copied.
     */
    data class Running(val partition: String, val index: Int, val total: Int) : BackupFlowState

    /** The run finished with a valid backup. */
    data class Done(val set: BackupSet) : BackupFlowState

    /**
     * The run stopped. No modem settings write is allowed until a run succeeds.
     *
     * @property failure Why the run stopped.
     * @property partition The partition at which it stopped, when there is one.
     * @property detail A short detail key from the copier, for example `timeout`. Never an identifier.
     */
    data class Failed(val failure: BackupFailure, val partition: String? = null, val detail: String? = null) :
        BackupFlowState
}
