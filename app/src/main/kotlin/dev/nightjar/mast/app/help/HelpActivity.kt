package dev.nightjar.mast.app.help

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.nightjar.mast.app.wiring.settingsstores.themeIsDark
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.design.theme.njSystemDark
import dev.nightjar.mast.ui.settings.home.SettingsPreferences
import dev.nightjar.mast.ui.timeline.state.empty.HelpLink
import kotlinx.coroutines.Dispatchers
import javax.inject.Inject

/**
 * The offline help viewer. It opens for the in-package action [HelpLink.ACTION_OPEN_HELP] and shows
 * the page named by the string extra [HelpLink.EXTRA_PAGE]. The pages and screenshots are APK
 * assets, so the viewer works with no network connection.
 */
@AndroidEntryPoint
class HelpActivity : ComponentActivity() {

    @Inject
    lateinit var settings: SettingsPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val page = HelpEntry.pageOf(intent)
        val loader = HelpLoader(AssetHelpFileSource(assets))
        setContent {
            // The same theme as the main activity, with the Theme choice of the Settings screen.
            val prefs by settings.prefs.collectAsStateWithLifecycle(initialValue = null)
            NjMastTheme(dark = themeIsDark(prefs?.theme, njSystemDark())) {
                HelpScreen(startPage = page, loader = loader, ioDispatcher = Dispatchers.IO, onClose = ::finish)
            }
        }
    }
}

/** Opens bundled help pages from any screen. */
object HelpEntry {

    /** The page that [intent] asks for, or the default page when it names none. */
    fun pageOf(intent: Intent?): String {
        val asked = try {
            intent?.getStringExtra(HelpLink.EXTRA_PAGE)
        } catch (_: RuntimeException) {
            // A malformed extras bundle from another caller.
            null
        }
        return asked?.trim()?.takeIf { it.isNotEmpty() } ?: HelpPages.DEFAULT_PAGE
    }

    /**
     * Opens [page] in the help viewer. Returns false when the viewer is not in this APK or does not
     * start. A page that is not bundled opens the viewer's "not in the app" state.
     */
    fun open(context: Context, page: String): Boolean = HelpLink.open(context, page)
}
