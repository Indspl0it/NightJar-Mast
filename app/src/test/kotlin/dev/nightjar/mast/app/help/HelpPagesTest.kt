package dev.nightjar.mast.app.help

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Page names, the base address and the address of each page. */
class HelpPagesTest {

    @Test
    fun `page names are stable and complete`() {
        assertThat(HelpPages.ALL).containsExactly(
            "install", "first-run", "status", "incidents", "protect", "lockdown", "safety", "export",
            "privacy", "self-tests", "troubleshooting", "glossary", "compat-matrix",
        ).inOrder()
        assertThat(HelpPages.isKnown("self-tests")).isTrue()
        assertThat(HelpPages.isKnown("compat-matrix")).isTrue()
        assertThat(HelpPages.isKnown(null)).isFalse()
        assertThat(HelpPages.isKnown("../../secrets")).isFalse()
        assertThat(HelpPages.isKnown("")).isFalse()
    }

    @Test
    fun `every listed page has a title`() {
        HelpPages.ALL.forEach { assertThat(pageTitle(it)).isNotNull() }
        assertThat(pageTitle("unknown")).isNull()
    }

    @Test
    fun `a blank or missing base gives no address`() {
        assertThat(HelpPages.urlFor("", "install")).isNull()
        assertThat(HelpPages.urlFor("   ", "install")).isNull()
        assertThat(HelpPages.urlFor(null, "install")).isNull()
        assertThat(HelpPages.normalisedBase("")).isNull()
    }

    @Test
    fun `a set base gives the address of each page`() {
        HelpPages.ALL.forEach {
            assertThat(HelpPages.urlFor("https://example.org/help", it)).isEqualTo("https://example.org/help/$it")
        }
    }

    @Test
    fun `the base loses blanks and trailing slashes`() {
        assertThat(HelpPages.urlFor("  https://example.org/help//  ", "privacy"))
            .isEqualTo("https://example.org/help/privacy")
        assertThat(HelpPages.normalisedBase("HTTP://example.org")).isEqualTo("HTTP://example.org")
    }

    @Test
    fun `an unusable base gives no address`() {
        listOf(
            "example.org/help",
            "ftp://example.org",
            "file:///sdcard",
            "javascript:alert(1)",
            "https://",
            "https:///path",
            "https://exa mple.org",
            "https://example.org\\x",
            "https://example.org/\u0000",
            "https://" + "a".repeat(600),
        ).forEach { assertThat(HelpPages.urlFor(it, "install")).isNull() }
    }

    @Test
    fun `an unknown page gives no address`() {
        assertThat(HelpPages.urlFor("https://example.org", "nope")).isNull()
        assertThat(HelpPages.urlFor("https://example.org", "../x")).isNull()
        assertThat(HelpPages.urlFor("https://example.org", null)).isNull()
    }
}
