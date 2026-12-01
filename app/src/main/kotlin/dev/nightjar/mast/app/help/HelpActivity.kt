package dev.nightjar.mast.app.help

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.nightjar.mast.BuildConfig
import dev.nightjar.mast.app.wiring.settingsstores.themeIsDark
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.design.theme.njSystemDark
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import dev.nightjar.mast.ui.timeline.state.empty.HelpLink
import javax.inject.Inject

/**
 * The help page list. It opens for the in-package action [HelpLink.ACTION_OPEN_HELP]. When the intent
 * names a page from the list, that page opens in the browser at once. Otherwise the list of pages
 * shows, and each row opens its page in the browser. The viewer is off when the build has no help
 * address.
 */
@AndroidEntryPoint
class HelpActivity : ComponentActivity() {

    @Inject
    lateinit var settings: SettingsPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = HelpLoader(BuildConfig.HELP_BASE_URL)
        if (!loader.available) {
            finish()
            return
        }
        val asked = HelpEntry.pageOf(intent)
        if (asked != null && savedInstanceState == null) {
            if (HelpEntry.start(this, loader, asked)) {
                finish()
                return
            }
        }
        enableEdgeToEdge()
        setContent {
            // The same theme as the main activity, with the Theme choice of the Settings screen.
            val prefs by settings.prefs.collectAsStateWithLifecycle(initialValue = null)
            NjMastTheme(dark = themeIsDark(prefs?.theme, njSystemDark())) {
                HelpScreen(
                    pages = loader.pages(),
                    onOpen = { page -> HelpEntry.start(this, loader, page) },
                    onClose = ::finish,
                )
            }
        }
    }
}

/** Opens help pages from any screen. */
object HelpEntry {

    /** The page that [intent] names when it is on the list, else null. */
    fun pageOf(intent: Intent?): String? {
        val asked = try {
            intent?.getStringExtra(HelpLink.EXTRA_PAGE)
        } catch (_: RuntimeException) {
            // A malformed extras bundle from another caller.
            null
        }
        return asked?.trim()?.takeIf { HelpPages.isKnown(it) }
    }

    /**
     * Opens [page] in the browser. Returns false when there is no address for it or no app can open
     * the address.
     */
    fun start(context: Context, loader: HelpLoader, page: String): Boolean {
        val intent = loader.intentFor(page) ?: return false
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Opens the help list or [page] through the in-package help activity. Returns false when the
     * activity is off (no help address in this build) or does not start.
     */
    fun open(context: Context, page: String): Boolean = HelpLink.open(context, page)
}
