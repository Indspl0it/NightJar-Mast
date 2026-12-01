package dev.nightjar.mast.quality.static.legal

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertFailsWith

/**
 * The Research screen shows one warning line. This check reads the string resource of that line the way
 * Android does and makes sure that it is real text, so a placeholder or a broken string fails the build.
 */
class ResearchWarningStringTest {

    // The real tree.

    @Test
    fun `the Research screen warning is real text, not a placeholder`() {
        val strings = File(ResearchWarning.repositoryRoot(), ResearchWarning.STRINGS_PATH)
        assertWithMessage("Missing ${ResearchWarning.STRINGS_PATH}").that(strings.isFile).isTrue()
        val appText = ResearchWarning.stringFromResources(strings.readText(Charsets.UTF_8), ResearchWarning.STRING_NAME)
        assertThat(appText).isNotEmpty()
        assertThat(appText).contains("raw modem data")
        assertThat(appText).doesNotContain("%")
    }

    // The string reader.

    @Test
    fun `the string reader finds the named string and ignores others`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <!-- A comment. -->
                <string name="research_home_title">Research</string>
                <string name="research_home_warning">Research tools show raw modem data.</string>
            </resources>
        """.trimIndent()
        assertThat(ResearchWarning.stringFromResources(xml, "research_home_warning"))
            .isEqualTo("Research tools show raw modem data.")
    }

    @Test
    fun `the string reader applies Android escapes and collapses white space`() {
        val xml = "<resources><string name=\"w\">  Don\\'t   use\n  a \\\"fake\\\" tower &amp; more.  </string></resources>"
        assertThat(ResearchWarning.stringFromResources(xml, "w")).isEqualTo("Don't use a \"fake\" tower & more.")
    }

    @Test
    fun `quoted Android text keeps its white space`() {
        val xml = "<resources><string name=\"w\">\"Two  spaces\" stay</string></resources>"
        assertThat(ResearchWarning.stringFromResources(xml, "w")).isEqualTo("Two  spaces stay")
    }

    @Test
    fun `a missing string fails`() {
        val xml = "<resources><string name=\"other\">Text</string></resources>"
        assertFailsWith<IllegalStateException> { ResearchWarning.stringFromResources(xml, "w") }
    }

    @Test
    fun `a string defined two times fails`() {
        val xml = "<resources><string name=\"w\">One</string><string name=\"w\">Two</string></resources>"
        assertFailsWith<IllegalStateException> { ResearchWarning.stringFromResources(xml, "w") }
    }

    @Test
    fun `a string with markup inside fails, because the warning is plain text`() {
        val xml = "<resources><string name=\"w\">Use <b>only</b> your phone.</string></resources>"
        assertFailsWith<IllegalStateException> { ResearchWarning.stringFromResources(xml, "w") }
    }

    @Test
    fun `an external entity is refused`() {
        val xml = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/hosts\">]>" +
            "<resources><string name=\"w\">&x;</string></resources>"
        assertFailsWith<Exception> { ResearchWarning.stringFromResources(xml, "w") }
    }
}

/** Reads the research warning from the string resources. */
internal object ResearchWarning {

    const val STRINGS_PATH = "ui/feature-research/src/main/res/values/strings_research_home.xml"
    const val STRING_NAME = "research_home_warning"

    /** Returns the text of the one string resource with this name, as Android shows it. */
    fun stringFromResources(xml: String, name: String): String {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isExpandEntityReferences = false
            isNamespaceAware = false
        }
        val document = factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
        val nodes = document.getElementsByTagName("string")
        val matches = (0 until nodes.length)
            .mapNotNull { nodes.item(it) as? Element }
            .filter { it.getAttribute("name") == name }
        check(matches.isNotEmpty()) { "No string named $name." }
        check(matches.size == 1) { "The string $name is defined ${matches.size} times." }
        val element = matches.first()
        check((0 until element.childNodes.length).none { element.childNodes.item(it) is Element }) {
            "The string $name holds markup. The warning is plain text."
        }
        return androidText(element.textContent)
    }

    /**
     * Applies the Android resource rules: white space outside double quotes collapses to one space and is trimmed,
     * unescaped double quotes are removed, and backslash escapes become their characters.
     */
    fun androidText(raw: String): String {
        val out = StringBuilder()
        var quoted = false
        var lastWasSpace = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '\\' && i + 1 < raw.length -> {
                    i += 1
                    out.append(
                        when (val e = raw[i]) {
                            'n' -> '\n'
                            't' -> '\t'
                            else -> e
                        },
                    )
                    lastWasSpace = false
                }
                c == '"' -> quoted = !quoted
                c.isWhitespace() && !quoted -> {
                    if (!lastWasSpace) out.append(' ')
                    lastWasSpace = true
                }
                else -> {
                    out.append(c)
                    lastWasSpace = false
                }
            }
            i += 1
        }
        return out.toString().trim(' ')
    }

    /** Finds the repository root: the first folder at or above the working folder with settings.gradle.kts. */
    fun repositoryRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "ui").isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root found above ${File("").absolutePath}.")
    }
}
