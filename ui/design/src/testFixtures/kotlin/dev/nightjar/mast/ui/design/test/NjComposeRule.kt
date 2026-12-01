package dev.nightjar.mast.ui.design.test

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import java.util.Locale
import java.util.TimeZone
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * A Compose test rule that also fixes the default time zone to the design zone and the default
 * locale to English (United Kingdom) for the test, and puts both back after it, also when the test
 * fails. Texts that show times and dates then read the same on every machine.
 *
 * Use it with the design Robolectric config:
 * ```
 * @RunWith(RobolectricTestRunner::class)
 * @Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
 * class StatusScreenTest {
 *     @get:Rule val rule = NjComposeRule()
 *
 *     @Test fun status() {
 *         rule.compose.setContent { StatusScreen(...) }
 *     }
 * }
 * ```
 */
class NjComposeRule : TestRule {
    /** The Compose rule, for content, finders and the test clock. */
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
}
