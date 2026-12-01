package dev.nightjar.mast.app.wiring.capability2

import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry as MergedRegistry

/**
 * Binds the capability registry of the app interface as a read-only view of the merged registry
 * of the data layer ([CoreCapabilityRegistry]).
 */
@Module
@InstallIn(SingletonComponent::class)
object CoreCapabilityWiringModule {

    @Provides
    @Singleton
    fun coreCapabilityRegistry(merged: MergedRegistry): CapabilityRegistry = CoreCapabilityRegistry(
        merged = merged,
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                NjLog.e(TAG, "A capability view job failed.", error)
            },
        ),
        wallMs = System::currentTimeMillis,
        device = ::thisDevice,
    )

    /** The facts of this phone for the matched profile [profileId]. */
    private fun thisDevice(profileId: String): DeviceProfileView = DeviceProfileView(
        profileId = profileId,
        manufacturer = Build.MANUFACTURER.orEmpty(),
        model = Build.MODEL.orEmpty(),
        device = Build.DEVICE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
    )

    private const val TAG = "NightJarCapability"
}
