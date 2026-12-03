package dev.nightjar.mast.app.help

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Page names, asset paths and the mapping of the repository links in the docs. */
class HelpPagesTest {

    @Test
    fun `every page has an asset and unknown names have none`() {
        HelpPages.USER_PAGES.forEach { assertThat(HelpPages.assetFor(it)).isEqualTo("help/user/$it.md") }
        assertThat(HelpPages.assetFor(HelpPages.COMPAT_MATRIX)).isEqualTo("help/compat/matrix.md")
        assertThat(HelpPages.assetFor("../../secrets")).isNull()
        assertThat(HelpPages.assetFor("")).isNull()
        assertThat(HelpPages.isKnown(null)).isFalse()
        assertThat(HelpPages.isKnown("self-tests")).isTrue()
    }

    @Test
    fun `relative links resolve from docs user`() {
        assertThat(HelpPages.repoPath("privacy.md")).isEqualTo("docs/user/privacy.md")
        assertThat(HelpPages.repoPath("./privacy.md#app-lock")).isEqualTo("docs/user/privacy.md")
        assertThat(HelpPages.repoPath("../compat/matrix.md?x=1")).isEqualTo("docs/compat/matrix.md")
        assertThat(HelpPages.repoPath("../../ui/feature-status/src/test/snapshots/status/status_dark.png"))
            .isEqualTo("ui/feature-status/src/test/snapshots/status/status_dark.png")
    }

    @Test
    fun `links that leave the repository or name another place are refused`() {
        listOf(
            "../../../etc/hosts",
            "/data/data/x.md",
            "https://example.com/a.png",
            "file:///sdcard/a.png",
            "content://x/a.png",
            "javascript:alert(1)",
            "a\\b.png",
            "a\u0000.png",
            "#only-a-fragment",
            "",
            "x".repeat(600) + ".md",
        ).forEach { assertThat(HelpPages.repoPath(it)).isNull() }
    }

    @Test
    fun `page links open bundled pages only`() {
        assertThat(HelpPages.pageForLink("self-tests.md")).isEqualTo("self-tests")
        assertThat(HelpPages.pageForLink("troubleshooting.md#no-root-access")).isEqualTo("troubleshooting")
        assertThat(HelpPages.pageForLink("../compat/matrix.md")).isEqualTo(HelpPages.COMPAT_MATRIX)
        assertThat(HelpPages.pageForLink("../legal/guardrails.md")).isNull()
        assertThat(HelpPages.pageForLink("unknown.md")).isNull()
        assertThat(HelpPages.pageForLink("https://example.com/install.md")).isNull()
    }

    @Test
    fun `image links map into the image folder, and other files do not`() {
        assertThat(HelpPages.imageAssetFor("../../ui/design/src/test/snapshots/protect/shields_dark_font100_ltr.png"))
            .isEqualTo("help/images/ui/design/src/test/snapshots/protect/shields_dark_font100_ltr.png")
        assertThat(HelpPages.imageAssetFor("photo.JPG")).isEqualTo("help/images/docs/user/photo.JPG")
        assertThat(HelpPages.imageAssetFor("install.md")).isNull()
        assertThat(HelpPages.imageAssetFor("https://example.com/a.png")).isNull()
        assertThat(HelpPages.imageAssetFor("../../../a.png")).isNull()
    }
}
