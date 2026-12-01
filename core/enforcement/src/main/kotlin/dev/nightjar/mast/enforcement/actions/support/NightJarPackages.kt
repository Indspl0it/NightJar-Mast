package dev.nightjar.mast.enforcement.actions.support

/**
 * The package names of the NightJar apps (this app and the other apps of the suite).
 * Mast never disables or changes them, whatever a device profile or a user choice says.
 */
object NightJarPackages {
    /** The prefix of every NightJar package name. */
    const val PREFIX: String = "dev.nightjar."

    /** True when [packageName] belongs to a NightJar app. */
    fun isNightJar(packageName: String): Boolean = packageName.startsWith(PREFIX)
}
