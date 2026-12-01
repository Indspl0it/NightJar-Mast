package dev.nightjar.mast.quality.static.vendorleak

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.test.assertFailsWith

class VendorLeakCheckTest {

    private val policyFile = "core/policy/src/main/kotlin/dev/nightjar/mast/policy/OemRule.kt"

    // The real tree.

    @Test
    fun `vendor-neutral code has no vendor word outside the allow-list`() {
        val scan = VendorLeakCheck.scan(
            VendorLeakCheck.readSources(VendorLeakCheck.repositoryRoot()),
            VendorLeakCheck.loadAllowList(),
        )
        assertWithMessage("Vendor words in vendor-neutral code:\n" + scan.leaks.joinToString("\n"))
            .that(scan.leaks).isEmpty()
        assertWithMessage("Allow-list entries that match nothing").that(scan.unusedAllowances).isEmpty()
    }

    @Test
    fun `the scan reads core and ui sources but not the core API or test sources`() {
        val paths = VendorLeakCheck.readSources(VendorLeakCheck.repositoryRoot()).map { it.path }
        assertThat(paths.any { it.startsWith("core/policy/src/main/") }).isTrue()
        assertThat(paths.any { it.startsWith("ui/") }).isTrue()
        assertThat(paths.none { it.startsWith("core/api/") }).isTrue()
        assertThat(paths.none { "/src/test/" in it || "/src/androidTest/" in it }).isTrue()
    }

    @Test
    fun `the scan reads YAML assets and value resources, but no other resource`() {
        val paths = VendorLeakCheck.readSources(VendorLeakCheck.repositoryRoot()).map { it.path }
        assertThat(paths.any { it.startsWith("core/detection/src/main/assets/") && it.endsWith(".yaml") }).isTrue()
        assertThat(paths.any { Regex("""/src/main/res/values[^/]*/[^/]+\.xml$""").containsMatchIn(it) }).isTrue()
        assertThat(paths.none { "/src/main/res/" in it && !Regex("""/src/main/res/values""").containsMatchIn(it) })
            .isTrue()
    }

    // Assets and resources.

    @Test
    fun `a vendor word in a YAML asset fails, also unquoted, but not in a YAML comment`() {
        val path = "core/detection/src/main/assets/analyzers/seed.yaml"
        val text = "id: seed\n# Pixel phones log this.\nsummary: \"Seen on Pixel\"\nhint: mediatek_only # exynos\n"
        val scan = VendorLeakCheck.scan(listOf(LeakSource(path, text)), emptyList())
        assertThat(scan.leaks.map { it.line to it.word }).containsExactly(3 to "pixel", 4 to "mediatek")
    }

    @Test
    fun `a hash inside a quoted YAML text is not a comment`() {
        val path = "core/detection/src/main/assets/analyzers/seed.yaml"
        val text = "title: \"Item #1 on oneplus\"\nother: 'it''s #2 qcom'\n"
        val scan = VendorLeakCheck.scan(listOf(LeakSource(path, text)), emptyList())
        assertThat(scan.leaks.map { it.line to it.word }).containsExactly(1 to "oneplus", 2 to "qcom")
    }

    @Test
    fun `a vendor word in a string or plurals value fails, but not in an XML comment`() {
        val path = "core/alerts/src/main/res/values/strings_seed.xml"
        val text = """
            <resources>
                <!-- Snapdragon phones
                     only. -->
                <string name="seed_title">Your OnePlus phone</string>
                <plurals name="seed_count">
                    <item quantity="one">%d Pixel tower</item>
                    <item quantity="other">%d towers</item>
                </plurals>
            </resources>
        """.trimIndent()
        val scan = VendorLeakCheck.scan(listOf(LeakSource(path, text)), emptyList())
        assertThat(scan.leaks.map { it.line to it.word }).containsExactly(4 to "oneplus", 6 to "pixel")
    }

    @Test
    fun `a vendor word in a JSON asset key fails`() {
        val path = "core/policy/src/main/assets/presets/seed.json"
        val text = "{\n  \"key\": \"qcom_fake_bts_barring\"\n}\n"
        val scan = VendorLeakCheck.scan(listOf(LeakSource(path, text)), emptyList())
        assertThat(scan.leaks.map { it.line to it.word }).containsExactly(2 to "qcom")
    }

    @Test
    fun `the allow-list resource parses and every entry has a reason`() {
        val entries = VendorLeakCheck.loadAllowList()
        assertThat(entries).isNotEmpty()
        assertThat(entries.all { it.reason.isNotBlank() }).isTrue()
    }

    // Seeded leaks.

    @Test
    fun `a seeded oplus literal in the policy module fails the check`() {
        val seeded = LeakSource(policyFile, "package x\n\nval oem = \"oplus\"\n")
        val scan = VendorLeakCheck.scan(listOf(seeded), VendorLeakCheck.loadAllowList())
        assertThat(scan.leaks.map { it.line to it.word }).containsExactly(3 to "oplus")
    }

    @Test
    fun `every vendor word fails in an identifier or a string, in any case`() {
        for (word in VendorLeakCheck.VENDOR_WORDS) {
            val asIdentifier = LeakSource(policyFile, "val is${word.uppercase()}Phone = true")
            val asString = LeakSource(policyFile, "val name = \"Built by ${word.replaceFirstChar { it.uppercase() }}\"")
            for (source in listOf(asIdentifier, asString)) {
                val scan = VendorLeakCheck.scan(listOf(source), emptyList())
                assertWithMessage(source.text).that(scan.leaks.map { it.word }).containsExactly(word)
            }
        }
    }

    @Test
    fun `a vendor word in a comment is not a leak`() {
        val text = "// The Qualcomm backend fills this.\nval x = 1 // not on OnePlus\n"
        assertThat(VendorLeakCheck.scan(listOf(LeakSource(policyFile, text)), emptyList()).leaks).isEmpty()
    }

    @Test
    fun `a vendor word in a string after a comment marker in another string is a leak`() {
        val text = "val url = \"http://example.invalid\"; val oem = \"mediatek\""
        val scan = VendorLeakCheck.scan(listOf(LeakSource(policyFile, text)), emptyList())
        assertThat(scan.leaks.map { it.word }).containsExactly("mediatek")
    }

    @Test
    fun `line numbers count from the start of the file`() {
        val text = "package x\n\n\nfun f() {\n    val chip = \"sm8750\"\n}\n"
        val scan = VendorLeakCheck.scan(listOf(LeakSource(policyFile, text)), emptyList())
        assertThat(scan.leaks.single().line).isEqualTo(5)
    }

    // Allow-list.

    @Test
    fun `an allow-list entry allows only its word in its files`() {
        val allowance = LeakAllowance("ui/design/src/main/kotlin/**", "pixel", "screen pixels", 1)
        val chart = LeakSource(
            "ui/design/src/main/kotlin/dev/nightjar/mast/ui/design/Chart.kt",
            "class PixelLine(val qcom: Int)",
        )
        val other = LeakSource("ui/feature-status/src/main/kotlin/dev/nightjar/mast/ui/status/S.kt", "val pixel = 1")
        val scan = VendorLeakCheck.scan(listOf(chart, other), listOf(allowance))
        assertThat(scan.leaks.map { it.path to it.word }).containsExactly(
            chart.path to "qcom",
            other.path to "pixel",
        )
        assertThat(scan.unusedAllowances).isEmpty()
    }

    @Test
    fun `a single star does not cross folders`() {
        val allowance = LeakAllowance("core/store/src/main/kotlin/*.kt", "qdb", "test", 1)
        val deep = LeakSource("core/store/src/main/kotlin/dev/X.kt", "val qdbRef = 1")
        val scan = VendorLeakCheck.scan(listOf(deep), listOf(allowance))
        assertThat(scan.leaks).hasSize(1)
        assertThat(scan.unusedAllowances).containsExactly(allowance)
        assertThat(scan.clean).isFalse()
    }

    @Test
    fun `allow-list lines without a reason, with an unknown word or without parts are refused`() {
        assertFailsWith<IllegalArgumentException> { VendorLeakCheck.parseAllowList("core/** | qdb |") }
        assertFailsWith<IllegalArgumentException> { VendorLeakCheck.parseAllowList("core/** | samsung | a reason") }
        assertFailsWith<IllegalArgumentException> { VendorLeakCheck.parseAllowList("core/** qdb a reason") }
        assertFailsWith<IllegalArgumentException> { VendorLeakCheck.parseAllowList(" | qdb | a reason") }
    }

    @Test
    fun `comments and empty lines in the allow-list are ignored`() {
        val entries = VendorLeakCheck.parseAllowList("# note\n\ncore/** | qdb | the schema column\n")
        assertThat(entries.map { it.line to it.word }).containsExactly(3 to "qdb")
    }
}
