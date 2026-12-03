package dev.nightjar.mast.app.help

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Opens every bundled page with networking disabled: once from the APK assets, and once from the
 * repository files with the same layout as the packaged assets.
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
    fun `every page opens from the APK assets`() {
        val loader = HelpLoader(AssetHelpFileSource(RuntimeEnvironment.getApplication().assets))
        HelpPages.ALL.forEach { page ->
            val document = loader.load(page)
            assertWithMessage("Page $page is not packaged as an asset").that(document)
                .isInstanceOf(HelpDocument.Loaded::class.java)
        }
    }

    @Test
    fun `every page opens from the repository with the asset layout`() {
        val loader = HelpLoader(RepositoryFiles(repositoryRoot()))
        HelpPages.ALL.forEach { page ->
            val document = loader.load(page)
            assertWithMessage("Page $page").that(document).isInstanceOf(HelpDocument.Loaded::class.java)
            val blocks = (document as HelpDocument.Loaded).blocks
            assertWithMessage("Page $page has a heading").that(blocks.firstOrNull())
                .isInstanceOf(HelpBlock.Heading::class.java)
        }
    }

    @Test
    fun `every link in the user guide opens a bundled page, and every screenshot maps to an asset`() {
        val root = repositoryRoot()
        val loader = HelpLoader(RepositoryFiles(root))
        HelpPages.USER_PAGES.forEach { page ->
            val blocks = (loader.load(page) as HelpDocument.Loaded).blocks
            val text = File(root, "docs/user/$page.md").readText()
            val mdLinks = Regex("""(?<!!)\[[^\]]*]\(([^)]+\.md[^)]*)\)""").findAll(text).map { it.groupValues[1] }.toList()
            mdLinks.forEach { link ->
                assertWithMessage("$page links $link").that(HelpPages.pageForLink(link)).isNotNull()
            }
            blocks.filterIsInstance<HelpBlock.Image>().forEach { image ->
                assertWithMessage("$page image ${image.alt}").that(image.asset).isNotNull()
                assertWithMessage("$page image ${image.alt} has a description").that(image.alt).isNotEmpty()
                assertWithMessage("$page image ${image.alt} file is in the repository")
                    .that(image.asset?.let { loader.image(it) }).isNotNull()
            }
        }
    }

    @Test
    fun `no help page tells the user to open a repository file`() {
        val root = repositoryRoot()
        val pages = HelpPages.USER_PAGES.map { "docs/user/$it.md" } + "docs/compat/matrix.md"
        val repoPath = Regex("""(^|[\s`(])(docs|app|core|ui|bridge|profiles|reference|quality|module|hook)/[\w./-]+""")
        pages.forEach { page ->
            val text = File(root, page).readText()
                .replace(Regex("""!?\[[^\]]*]\([^)]*\)""")) { match -> match.value.substringBefore("](") }
            val hit = repoPath.find(text)?.value?.trim()
            assertWithMessage("$page names the repository path $hit").that(hit).isNull()
        }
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

    /** The repository files under the asset names that the build gives them. */
    private class RepositoryFiles(private val root: File) : HelpFileSource {
        override fun open(path: String): InputStream? {
            val repo = when {
                path.startsWith("help/user/") -> "docs/user/" + path.removePrefix("help/user/")
                path == "help/compat/matrix.md" -> "docs/compat/matrix.md"
                path.startsWith("help/images/") -> path.removePrefix("help/images/")
                else -> return null
            }
            val file = File(root, repo)
            return if (file.isFile) file.inputStream() else null
        }
    }

    private fun repositoryRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "docs/user").isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root above ${File("").absolutePath}")
    }
}
