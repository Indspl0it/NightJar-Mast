package dev.nightjar.mast.enforcement.actions.support

/**
 * The answer to one package enable or disable.
 *
 * @param done True when the package change was made.
 * @param oldValueNotSaved True when the bridge could not save the old package state. The change still
 *   ran, and the action result passes the flag on so the user notice can show it.
 */
data class PackageChange(val done: Boolean, val oldValueNotSaved: Boolean = false) {
    companion object {
        /** The change was made and the old state was saved. */
        val DONE = PackageChange(done = true)

        /** The change was not made. */
        val FAILED = PackageChange(done = false)
    }
}
