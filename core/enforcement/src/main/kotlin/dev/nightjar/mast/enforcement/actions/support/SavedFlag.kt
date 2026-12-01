package dev.nightjar.mast.enforcement.actions.support

import dev.nightjar.mast.core.api.action.ApplyResult

/**
 * Carries the outcome of an action memory write into an apply result.
 *
 * A change is never refused because NightJar cannot save its own state. The change runs, and when
 * the memory write failed, the result says that the old value was not saved. A result that is not
 * [ApplyResult.Applied] stays as it is: a failure or an uncertain change has its own cause.
 *
 * @param saved True when the memory write before or after the change succeeded.
 */
fun ApplyResult.savedFlag(saved: Boolean): ApplyResult =
    if (!saved && this is ApplyResult.Applied) copy(oldValueNotSaved = true) else this
