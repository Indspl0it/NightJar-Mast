package dev.nightjar.mast.app.help

import android.app.Application
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the offline help viewer: a bundled page with each block type and the page that is not
 * in the app, in the shared matrix. The page text is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], application = Application::class, qualifiers = DesignFixtures.QUALIFIERS)
class HelpScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private val files = mapOf(
        "help/user/status.md" to """
            # The status screen

            The status screen shows one verdict for each SIM. Open the [install guide](install.md) first.

            ## What the verdict means

            - Secure: the checks found nothing unusual.
            - Info: a change to know about. Not a risk.
            - Suspicious: something unusual happened. Read the reason.
            - Threat: a pattern that matches an attack. Open the incident.

            1. Open the incident.
            2. Read the evidence.

            | Network type | Encryption |
            |---|---|
            | 4G | On |
            | 2G | Not known |

            > NightJar cannot see the network side of the connection.
        """.trimIndent(),
    )
    private val loader = HelpLoader { path -> files[path]?.let { ByteArrayInputStream(it.toByteArray()) } }

    // Each state goes through the shared harness in the shared matrix (dark and light).
    private fun page(name: String, page: String) = screenshots.njScreenshot(name) {
        HelpScreen(startPage = page, loader = loader, ioDispatcher = Dispatchers.Unconfined, onClose = {})
    }

    @Test
    fun bundledPage() = page("help_status", "status")

    @Test
    fun pageNotInTheApp() = page("help_missing", "not-a-page")
}
