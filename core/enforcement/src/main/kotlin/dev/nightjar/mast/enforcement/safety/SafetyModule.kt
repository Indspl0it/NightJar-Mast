package dev.nightjar.mast.enforcement.safety

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The device profile source is optional: the app binds [ActiveDeviceProfile] to add facts about a
 * phone, never to allow or refuse a write. The app has no path ban of its own. The one write ban,
 * the IMEI, lives in the bridge writer; its refusal comes back as a never-touch refusal.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SafetyModule {
    @BindsOptionalOf
    abstract fun activeDeviceProfile(): ActiveDeviceProfile
}
