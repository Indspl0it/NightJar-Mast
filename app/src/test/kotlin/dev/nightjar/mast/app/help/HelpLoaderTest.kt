package dev.nightjar.mast.app.help

import android.app.Application
import android.content.Intent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The loader lists pages and builds browser intents only when the build has a help address. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HelpLoaderTest {

    @Test
    fun `a blank base hides every help entry`() {
        listOf("", "  ", null, "not a url").forEach { base ->
            val loader = HelpLoader(base)
            assertThat(loader.available).isFalse()
            assertThat(loader.pages()).isEmpty()
            assertThat(loader.urlFor("install")).isNull()
            assertThat(loader.intentFor("install")).isNull()
        }
    }

    @Test
    fun `a set base lists every page`() {
        val loader = HelpLoader("https://example.org/help")
        assertThat(loader.available).isTrue()
        assertThat(loader.pages()).isEqualTo(HelpPages.ALL)
    }

    @Test
    fun `a page opens the right address in the browser`() {
        val loader = HelpLoader("https://example.org/help/")
        val intent = loader.intentFor("privacy")!!
        assertThat(intent.action).isEqualTo(Intent.ACTION_VIEW)
        assertThat(intent.data.toString()).isEqualTo("https://example.org/help/privacy")
        assertThat(intent.categories).contains(Intent.CATEGORY_BROWSABLE)
    }

    @Test
    fun `an unknown page has no intent`() {
        val loader = HelpLoader("https://example.org/help")
        assertThat(loader.intentFor("nope")).isNull()
        assertThat(loader.intentFor(null)).isNull()
    }

    @Test
    fun `the intent extra names only a listed page`() {
        val known = Intent().putExtra("page", " self-tests ")
        val unknown = Intent().putExtra("page", "../../x")
        assertThat(HelpEntry.pageOf(known)).isEqualTo("self-tests")
        assertThat(HelpEntry.pageOf(unknown)).isNull()
        assertThat(HelpEntry.pageOf(Intent())).isNull()
        assertThat(HelpEntry.pageOf(null)).isNull()
    }
}
