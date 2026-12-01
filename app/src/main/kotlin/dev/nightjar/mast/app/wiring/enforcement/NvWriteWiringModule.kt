package dev.nightjar.mast.app.wiring.enforcement

import android.content.Context
import android.content.res.AssetManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.backend.bridgeclient.command.BridgeBackupStatus
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.command.BridgeNvStore
import dev.nightjar.mast.backend.bridgeclient.command.RestoreAllResult
import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails
import dev.nightjar.mast.dal.api.profile.GpsConfPath
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.UnsupportedCapability
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.NvApplies
import dev.nightjar.mast.dal.registry.profile.NvRevert
import dev.nightjar.mast.dal.registry.profile.toNvAllowList
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMap
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapDecoder
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapSource
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction
import dev.nightjar.mast.enforcement.restore.ModemRestoreAll
import dev.nightjar.mast.enforcement.safety.ActiveDeviceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Singleton
import dev.nightjar.mast.dal.api.profile.NvApplies as DetailApplies
import dev.nightjar.mast.dal.api.profile.NvRevert as DetailRevert

/**
 * Wires the modem setting write path: the modem hardening actions reach the bridge guarded writer
 * through these bindings, and nothing else in the app writes a modem setting.
 *
 * - [NvStore]: [BridgeNvStore] over the bridge commands. The modem setting explorer reads through
 *   it too (read-only view).
 * - [ActiveDeviceProfile]: the matched device profile, for the allow-list check.
 * - [NvFeatureMapSource]: the device data file `nvfeatures/<profile>.json`. A profile without the
 *   file supports none of the modem hardening features.
 * - The mechanism encoding (`on`, `off`) of each modem hardening action.
 * - [ModemRestoreAll]: the bridge restore-all, which restore everything uses only when the journal
 *   cannot be read.
 */
@Module
@InstallIn(SingletonComponent::class)
object NvWriteWiringModule {
    @Provides
    @Singleton
    fun nvStore(commands: BridgeCommands, matched: MatchedDeviceProfile): BridgeNvStore =
        BridgeNvStore(commands, allowList = { matched.profile?.toNvAllowList().orEmpty() })

    @Provides
    @Singleton
    fun nvStoreApi(store: BridgeNvStore): NvStore = store

    @Provides
    @Singleton
    fun modemRestoreAll(store: BridgeNvStore): ModemRestoreAll = ModemRestoreAll {
        when (val result = store.restoreAll()) {
            is RestoreAllResult.Done -> result.failed == 0
            is RestoreAllResult.NotDone -> false
        }
    }

    @Provides
    @Singleton
    fun activeDeviceProfile(matched: MatchedDeviceProfile): ActiveDeviceProfile =
        ActiveDeviceProfile { matched.profile?.let(::detailsOf) }

    @Provides
    @Singleton
    fun featureMap(@ApplicationContext context: Context, matched: MatchedDeviceProfile): NvFeatureMapSource =
        AssetNvFeatureMapSource(context.assets) { matched.profile?.profile }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.QCOM_FAKE_BTS_BARRING)
    fun fakeBtsBarringEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.DISABLE_MDT)
    fun disableMdtEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.LPP_GATING)
    fun lppGatingEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.LEGACY_POSITIONING_KNOBS)
    fun legacyPositioningEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.REDIRECTION_HARDENING)
    fun redirectionHardeningEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    @Provides
    @IntoMap
    @StringKey(NvHardeningAction.REJECT_BACKOFF)
    fun rejectBackoffEncoding(): MechanismEncoding = MechanismEncoding { NvHardeningAction.encode(it) }

    /**
     * The device layer view of [profile]. A generic profile keeps no allow-list
     * ([DeviceProfileDetails.isGeneric]).
     */
    fun detailsOf(profile: DeviceProfile): DeviceProfileDetails = DeviceProfileDetails(
        profileId = profile.profile,
        chipsetBackend = profile.backend,
        oemExtension = profile.oemExtension,
        nvAllowList = profile.nvAllowList.distinctBy { it.path }.map { item ->
            NvAllowEntry(
                path = item.path,
                encoding = item.encoding,
                maxBytes = item.maxBytes,
                writable = item.writable,
                applies = when (item.applies) {
                    NvApplies.LIVE -> DetailApplies.LIVE
                    NvApplies.ON_MODEM_RESTART -> DetailApplies.ON_MODEM_RESTART
                    NvApplies.UNKNOWN -> DetailApplies.UNKNOWN
                },
                revert = when (item.revert) {
                    NvRevert.RESTORE_PREV -> DetailRevert.RESTORE_PREV
                    NvRevert.UNLINK_IF_ABSENT -> DetailRevert.UNLINK_IF_ABSENT
                },
            )
        },
        backupPartitions = profile.backupPartitions,
        gpsConfPaths = profile.gpsConf.map { GpsConfPath(it.path, it.verified) },
        quirks = profile.quirks.toSet(),
        maskSets = setOf(MASK_MINIMAL, MASK_STANDARD, MASK_RESEARCH),
        noteKeys = emptyList(),
        unsupportedCapabilities = profile.unsupportedCapabilities.map {
            UnsupportedCapability(id = it.id, reason = it.reason.reasonKey)
        },
    )

    private const val MASK_MINIMAL = "minimal"
    private const val MASK_STANDARD = "standard"
    private const val MASK_RESEARCH = "research"
}

/**
 * Reads the feature map of the matched profile from the app assets once, then keeps it. No
 * profile, no file or a file that is not valid gives null: the actions are then not supported.
 */
class AssetNvFeatureMapSource(
    private val assets: AssetManager,
    private val profileId: () -> String?,
) : NvFeatureMapSource {
    private val lock = Mutex()

    @Volatile
    private var loaded: Result? = null

    private class Result(val map: NvFeatureMap?)

    override suspend fun current(): NvFeatureMap? {
        loaded?.let { return it.map }
        return lock.withLock { (loaded ?: Result(read()).also { loaded = it }).map }
    }

    private suspend fun read(): NvFeatureMap? = withContext(Dispatchers.IO) {
        val id = profileId()?.takeIf { PROFILE_ID.matches(it) } ?: return@withContext null
        val text = try {
            assets.open("$DIR/$id.json", AssetManager.ACCESS_STREAMING).use { input ->
                val bytes = input.readNBytes(NvFeatureMapDecoder.MAX_FILE_BYTES + 1)
                if (bytes.size > NvFeatureMapDecoder.MAX_FILE_BYTES) null else bytes.toString(Charsets.UTF_8)
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IOException) {
            null
        } ?: return@withContext null
        NvFeatureMapDecoder.decode(text, id)
    }

    companion object {
        /** The asset folder of the feature maps, next to the device profiles. */
        const val DIR: String = "nvfeatures"

        private val PROFILE_ID = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
    }
}
