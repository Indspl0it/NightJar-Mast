package dev.nightjar.mast.enforcement.guide

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.R
import dev.nightjar.mast.enforcement.backup.BackupPartitionList
import dev.nightjar.mast.enforcement.backup.BackupValidity
import dev.nightjar.mast.enforcement.backup.BackupValidityReader
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/** The state of the guide for a host screen. */
sealed interface RestoreGuideState {
    /** The guide is ready. */
    data class Ready(val guide: RestoreGuide) : RestoreGuideState

    /** The bundled guide could not be read. The host shows a short error text. */
    data object LoadFailed : RestoreGuideState
}

/** Reads the bundled template. The template is part of the app, so no network is used. */
fun interface GuideTemplateReader {
    /** The template text. Throws [IOException] when it cannot be read. */
    fun read(): String
}

/**
 * Makes the restore guide from the bundled template and the backup state. It works offline: the
 * template is an app asset and the backup state is on the phone.
 *
 * - A valid backup fills in the partitions, files and SHA-256 values of its manifest.
 * - No valid backup (or no backup reader in this build) gives the guide that says so first and
 *   links to the backup flow. A reader that fails counts as `unreadable`, never as a valid backup.
 */
@Singleton
class RestoreGuideSource internal constructor(
    private val template: GuideTemplateReader,
    private val texts: GuideTexts,
    private val validity: Optional<BackupValidityReader>,
    private val partitions: Optional<BackupPartitionList>,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        validity: Optional<BackupValidityReader>,
        partitions: Optional<BackupPartitionList>,
    ) : this(assetReader(context), textsOf(context), validity, partitions)

    /** The guide now. It reads a small app asset, so call it off the main thread. */
    suspend fun load(): RestoreGuideState {
        val text = try {
            template.read()
        } catch (_: IOException) {
            return RestoreGuideState.LoadFailed
        }
        return RestoreGuideState.Ready(RestoreGuideTemplate.render(text, backup(), texts))
    }

    private suspend fun backup(): GuideBackup {
        val state = if (validity.isPresent) {
            try {
                validity.get().validity()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                BackupValidity.Unreadable
            }
        } else {
            null
        }
        return when (state) {
            is BackupValidity.Valid -> GuideBackup.Valid(state.set)
            null -> GuideBackup.None(REASON_NOT_AVAILABLE, profilePartitions())
            else -> GuideBackup.None(state.reason, profilePartitions())
        }
    }

    private fun profilePartitions(): List<String> = try {
        if (partitions.isPresent) partitions.get().partitions() else emptyList()
    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
        emptyList()
    }

    internal companion object {
        const val REASON_NOT_AVAILABLE: String = "not_available"

        fun assetReader(context: Context): GuideTemplateReader = GuideTemplateReader {
            context.assets.open(RestoreGuideTemplate.ASSET_PATH).use { it.readBytes().toString(Charsets.UTF_8) }
        }

        fun textsOf(context: Context): GuideTexts = GuideTexts(
            reasons = mapOf(
                "missing" to context.getString(R.string.enforcement_guide_reason_missing),
                "build_changed" to context.getString(R.string.enforcement_guide_reason_build_changed),
                "build_unknown" to context.getString(R.string.enforcement_guide_reason_build_unknown),
                "incomplete" to context.getString(R.string.enforcement_guide_reason_incomplete),
                "no_partitions" to context.getString(R.string.enforcement_guide_reason_no_partitions),
                "unreadable" to context.getString(R.string.enforcement_guide_reason_unreadable),
                REASON_NOT_AVAILABLE to context.getString(R.string.enforcement_guide_reason_not_available),
            ),
            unknownReason = context.getString(R.string.enforcement_guide_reason_unknown),
            backupLink = context.getString(R.string.enforcement_guide_backup_link),
            notValid = context.getString(R.string.enforcement_guide_not_valid),
        )
    }
}

/** The backup partition list is a port of the device profile. Until the app binds it, the guide lists none. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class RestoreGuideModule {
    @BindsOptionalOf
    abstract fun partitionList(): BackupPartitionList
}
