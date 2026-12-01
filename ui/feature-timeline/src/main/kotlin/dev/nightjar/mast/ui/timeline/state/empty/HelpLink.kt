package dev.nightjar.mast.ui.timeline.state.empty

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager

/**
 * The names of the in-app help link. The help activity registers for [ACTION_OPEN_HELP] in this
 * package and reads the page name from [EXTRA_PAGE]. It opens the page on the help website in the
 * browser. The activity is off when the build has no help address, so [open] then returns false.
 */
object HelpLink {
    /** The action of the help viewer activity. */
    const val ACTION_OPEN_HELP: String = "dev.nightjar.mast.action.OPEN_HELP"

    /** The string extra that names the help page. */
    const val EXTRA_PAGE: String = "page"

    /** The page with the safe self-tests. */
    const val PAGE_SELF_TESTS: String = "self-tests"

    /** An explicit in-package intent that opens [page] in the help viewer of [packageName]. */
    fun intent(packageName: String, page: String): Intent = Intent(ACTION_OPEN_HELP)
        .setPackage(packageName)
        .putExtra(EXTRA_PAGE, page)

    /**
     * Opens [page] when this package has an activity for it. Returns false, and starts nothing, when
     * no activity resolves the intent or the start fails.
     */
    fun open(context: Context, page: String): Boolean {
        val intent = intent(context.packageName, page)
        val resolved = try {
            context.packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
        } catch (_: RuntimeException) {
            null
        }
        if (resolved == null) return false
        if (context.findActivity() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        var depth = 0
        while (current != null && depth < MAX_WRAPPER_DEPTH) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    /** A context wraps another only a few times. The limit stops a broken wrapper chain. */
    private const val MAX_WRAPPER_DEPTH = 32
}
