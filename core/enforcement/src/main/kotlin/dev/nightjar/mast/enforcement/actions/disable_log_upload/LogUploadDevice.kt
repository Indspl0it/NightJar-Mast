package dev.nightjar.mast.enforcement.actions.disable_log_upload

import dev.nightjar.mast.enforcement.actions.support.PackageChange

/** The state of one package for user 0. */
enum class PackageState(val key: String) {
    ENABLED("enabled"),
    DISABLED("disabled"),

    /** The package is not on this phone. There is nothing to disable. */
    NOT_INSTALLED("not_installed"),
    ;

    companion object {
        fun of(key: String): PackageState? = entries.firstOrNull { it.key == key }
    }
}

/** One read of a setting. */
sealed interface SettingRead {
    /** The setting has [value], or does not exist when [value] is null. */
    data class Value(val value: String?) : SettingRead

    /** The setting could not be read. */
    data object Unknown : SettingRead
}

/**
 * The inventory of this phone (uploader packages and upload settings), from its device profile.
 * The app binds it. Without a binding, or when it gives null, the action is not supported.
 */
fun interface LogUploadInventorySource {
    /** The inventory, or null when the phone has none. Called once, at the first use. */
    fun inventory(): LogUploadInventory?
}

/**
 * The privileged calls of the action. The app binds it to the root path (`pm disable-user --user 0`,
 * `pm enable`, `settings put` and `settings delete`). Without a binding the action is not supported.
 *
 * Every call answers quickly and never throws for a refused change: it returns null or false.
 */
interface LogUploadDevice {
    /** The state of [pkg], or null when it cannot be read. */
    suspend fun packageState(pkg: String): PackageState?

    /**
     * Enables or disables [pkg] for user 0. The answer says if the call succeeded and if the old
     * state was not saved.
     */
    suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange

    /** Reads one setting. */
    suspend fun readSetting(namespace: SettingNamespace, key: String): SettingRead

    /** Writes one setting, or deletes it when [value] is null. True when the call succeeded. */
    suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean
}
