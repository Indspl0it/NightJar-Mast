package dev.nightjar.mast.enforcement.safety

import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails

/**
 * The device profile that matched this phone, with its modem file allow-list. The app binds it from the profile registry.
 *
 * When nothing binds it, or [current] returns null or throws, the safety checks treat the phone
 * as an unknown device: every modem file plan is refused.
 */
fun interface ActiveDeviceProfile {
    /** The matched profile, or null when no profile matched. */
    suspend fun current(): DeviceProfileDetails?
}
