package dev.nightjar.mast.enforcement.safety

import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails
import kotlinx.coroutines.CancellationException

/** What the safety checks know about the device profile. */
internal sealed interface ProfileState {
    /** A profile matched. It can still be a generic profile. */
    data class Known(val profile: DeviceProfileDetails) : ProfileState

    /** No profile source is bound, or no profile matched. */
    data object None : ProfileState

    /** The profile source failed. [cause] is the error class name. */
    data class Failed(val cause: String) : ProfileState
}

/** Reads [source] and never throws, except to pass on a cancellation. */
internal suspend fun readProfile(source: ActiveDeviceProfile?): ProfileState {
    if (source == null) return ProfileState.None
    return try {
        source.current()?.let { ProfileState.Known(it) } ?: ProfileState.None
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ProfileState.Failed(e::class.java.simpleName)
    }
}
