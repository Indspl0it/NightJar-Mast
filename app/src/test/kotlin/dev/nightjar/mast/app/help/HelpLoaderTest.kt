package dev.nightjar.mast.app.help

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Loads help pages and images from fake file sources with networking disabled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HelpLoaderTest {

    private var previousProxy: ProxySelector? = null

    /** Any connection attempt through java.net fails the test. */
    @Before
    fun disableNetwork() {
        previousProxy = ProxySelector.getDefault()
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = throw AssertionError("The help viewer opened $uri")
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
            },
        )
    }

    @After
    fun restoreNetwork() {
        ProxySelector.setDefault(previousProxy)
    }

    @Test
    fun `an unknown page, a missing file and a read error are missing, not a crash`() {
        val broken = HelpFileSource { path -> if (path.endsWith("install.md")) throw IOException("bad") else null }
        val loader = HelpLoader(broken)
        assertThat(loader.load("no-such-page")).isEqualTo(HelpDocument.Missing("no-such-page"))
        assertThat(loader.load("install")).isEqualTo(HelpDocument.Missing("install"))
        assertThat(loader.load("privacy")).isEqualTo(HelpDocument.Missing("privacy"))
    }

    @Test
    fun `a file larger than the limit is not read`() {
        val huge = HelpFileSource { ByteArrayInputStream(ByteArray(HelpLoader.MAX_PAGE_BYTES + 1) { 'a'.code.toByte() }) }
        assertThat(HelpLoader(huge).load("install")).isEqualTo(HelpDocument.Missing("install"))
    }

    @Test
    fun `images load only from the image folder`() {
        val files = HelpFileSource { path -> if (path == "help/images/a.png") ByteArrayInputStream(byteArrayOf(1, 2)) else null }
        val loader = HelpLoader(files)
        assertThat(loader.image("help/images/a.png")).isEqualTo(byteArrayOf(1, 2))
        assertThat(loader.image("help/user/install.md")).isNull()
        assertThat(loader.image("help/images/../user/install.md")).isNull()
        assertThat(loader.image("help/images/missing.png")).isNull()
    }

    @Test
    fun `the page of an intent falls back to the first page`() {
        assertThat(HelpEntry.pageOf(null)).isEqualTo(HelpPages.DEFAULT_PAGE)
        val intent = android.content.Intent().putExtra("page", "  self-tests ")
        assertThat(HelpEntry.pageOf(intent)).isEqualTo("self-tests")
        assertThat(HelpEntry.pageOf(android.content.Intent().putExtra("page", " "))).isEqualTo(HelpPages.DEFAULT_PAGE)
    }
}
