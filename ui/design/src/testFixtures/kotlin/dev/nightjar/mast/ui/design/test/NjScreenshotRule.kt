package dev.nightjar.mast.ui.design.test

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Dp
import java.util.Locale
import java.util.TimeZone
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The screenshot test rule: a Compose test rule that also fixes the default time zone to the design
 * zone and the default locale to English (United Kingdom) for the test, and puts both back after
 * it, also when the test fails.
 *
 * Use it with the design Robolectric config:
 * ```
 * @RunWith(RobolectricTestRunner::class)
 * @GraphicsMode(GraphicsMode.Mode.NATIVE)
 * @Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
 * class StatusScreenshotTest {
 *     @get:Rule val screenshots = NjScreenshotRule()
 *
 *     @Test fun status() = screenshots.njScreenshot("status") { StatusScreen(...) }
 * }
 * ```
 * One test records one golden name, because a Compose test rule sets its content once.
 */
class NjScreenshotRule : TestRule {
    /** The Compose rule, for finders and the test clock. */
    val compose: ComposeContentTestRule = createComposeRule()

    override fun apply(base: Statement, description: Description): Statement {
        val fixed = object : Statement() {
            override fun evaluate() {
                val zone = TimeZone.getDefault()
                val locale = Locale.getDefault()
                TimeZone.setDefault(TimeZone.getTimeZone(DesignFixtures.ZONE))
                Locale.setDefault(Locale.UK)
                try {
                    base.evaluate()
                } finally {
                    TimeZone.setDefault(zone)
                    Locale.setDefault(locale)
                }
            }
        }
        return compose.apply(fixed, description)
    }

    /**
     * Records [name] for each of [variants]. See [ComposeContentTestRule.njScreenshot].
     */
    fun njScreenshot(
        name: String,
        variants: List<ScreenshotVariant> = ScreenshotVariant.MATRIX,
        width: Dp = DesignFixtures.SCREEN.width,
        height: Dp? = DesignFixtures.SCREEN.height,
        tall: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        compose.njScreenshot(name, variants, width, height, tall, content)
    }
}
