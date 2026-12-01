package dev.nightjar.mast.enforcement.actions.disable_log_upload

import dev.nightjar.mast.enforcement.actions.support.NightJarPackages

/** One system setting that the action sets, with the value that stops the upload. */
data class UploadSetting(val namespace: SettingNamespace, val key: String, val target: String) {
    init {
        require(KEY.matches(key)) { "Not a setting key: \"$key\"" }
        require(target.length <= MAX_VALUE_LENGTH) { "The setting value is too long." }
    }

    /** The item name in the action memory, for example `system/bug_report`. */
    val item: String get() = "${namespace.key}/$key"

    companion object {
        /** The longest setting value that the action reads or writes. */
        const val MAX_VALUE_LENGTH: Int = 256

        private val KEY = Regex("^[A-Za-z0-9_.:]{1,96}$")
    }
}

/** The settings tables that the action uses. */
enum class SettingNamespace(val key: String) {
    SYSTEM("system"),
    SECURE("secure"),
    GLOBAL("global"),
}

/**
 * What the action changes: the uploader packages it disables and the settings it sets.
 *
 * The lists come from the device profile (see `ProfileLogUpload`). The profile decides which
 * packages are in [packages]; this code keeps no list of packages of its own. The one rule that
 * stays: a package of the NightJar apps ([NightJarPackages.PREFIX]) is never in an inventory,
 * so Mast never touches the other apps of the suite. No system property is written: a survey
 * could not show the effect of any of them.
 */
data class LogUploadInventory(
    val packages: List<String>,
    val settings: List<UploadSetting>,
) {
    init {
        require(packages.size <= MAX_ITEMS && settings.size <= MAX_ITEMS) { "The inventory is too long." }
        require(packages.all { PACKAGE.matches(it) }) { "The inventory has a package name that is not valid." }
        require(packages.none(NightJarPackages::isNightJar)) { "The inventory has a NightJar package." }
        require(packages.toSet().size == packages.size) { "The inventory has a package twice." }
        require(settings.map { it.item }.toSet().size == settings.size) { "The inventory has a setting twice." }
    }

    companion object {
        /** The most packages or settings in one inventory. */
        const val MAX_ITEMS: Int = 32

        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        /** No packages and no settings: the phone has no inventory, and the action is not supported. */
        val EMPTY: LogUploadInventory = LogUploadInventory(emptyList(), emptyList())

        /**
         * Parses the inventory from the text lists of a device profile: [packages] are package
         * names, [settings] are `namespace/key=value` (for example `global/bug_report=0`). An entry
         * that is not valid is skipped, and so is a package twice or a NightJar package. Null when
         * no entry is valid.
         */
        fun fromProfileTexts(
            packages: List<String>,
            settings: List<String>,
        ): LogUploadInventory? {
            val pkgs = packages.map { it.trim() }
                .filter { PACKAGE.matches(it) && !NightJarPackages.isNightJar(it) }
                .distinct()
                .take(MAX_ITEMS)
            val sets = settings.mapNotNull { settingOf(it) }.distinctBy { it.item }.take(MAX_ITEMS)
            if (pkgs.isEmpty() && sets.isEmpty()) return null
            return LogUploadInventory(pkgs, sets)
        }

        /** One `namespace/key=value` entry, or null when it is not valid. */
        fun settingOf(text: String): UploadSetting? {
            val name = text.substringBefore('=', missingDelimiterValue = "").trim()
            if (name.isEmpty()) return null
            val value = text.substringAfter('=')
            val namespace = SettingNamespace.entries.firstOrNull { name.startsWith(it.key + "/") } ?: return null
            val key = name.removePrefix(namespace.key + "/")
            return try {
                UploadSetting(namespace, key, value)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
