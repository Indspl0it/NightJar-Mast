package dev.nightjar.mast.app.wiring.logupload

import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventory

/**
 * The log upload inventory of a device profile. It is in the data of the profile's OEM extension:
 * - `log_upload_packages`: the uploader package names that the action may disable;
 * - `log_upload_settings`: the upload settings as `namespace/key=value`, for example
 *   `global/bug_report=0`.
 * A phone whose profile lists neither (or that has no profile) has no inventory: the disable log
 * upload action is then not supported, and its control capabilities are not offered.
 */
object ProfileLogUpload {
    /** The OEM data item of the uploader packages. */
    const val PACKAGES_ITEM: String = "log_upload_packages"

    /** The OEM data item of the upload settings. */
    const val SETTINGS_ITEM: String = "log_upload_settings"

    /** The inventory of [profile], or null when it lists none. */
    fun of(profile: DeviceProfile?): LogUploadInventory? {
        val data = profile?.oemExtension?.let { profile.oem[it] } ?: return null
        val packages = (data[PACKAGES_ITEM] as? OemValue.Texts)?.texts.orEmpty()
        val settings = (data[SETTINGS_ITEM] as? OemValue.Texts)?.texts.orEmpty()
        return LogUploadInventory.fromProfileTexts(packages, settings)
    }
}
