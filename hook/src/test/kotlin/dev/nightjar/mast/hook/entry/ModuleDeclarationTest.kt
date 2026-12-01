package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.w3c.dom.Element

/** Checks the files LSPosed reads. Gradle runs unit tests with the module directory as the working directory. */
class ModuleDeclarationTest {

    private val main = File("src/main")

    private fun xml(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

    private fun metaData(): Map<String, Element> {
        val nodes = xml(File(main, "AndroidManifest.xml")).getElementsByTagName("meta-data")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .associateBy { it.getAttribute("android:name") }
    }

    @Test
    fun manifestMarksTheAppAsAnXposedModule() {
        val meta = metaData()

        assertThat(meta.getValue("xposedmodule").getAttribute("android:value")).isEqualTo("true")
        assertThat(meta.getValue("xposedminversion").getAttribute("android:value").toInt()).isAtLeast(93)
        assertThat(meta.getValue("xposeddescription").getAttribute("android:resource"))
            .isEqualTo("@string/xposed_module_description")
    }

    @Test
    fun manifestPointsAtTheScopeArray() {
        assertThat(metaData().getValue("xposedscope").getAttribute("android:resource"))
            .isEqualTo("@array/xposed_scope")
    }

    @Test
    fun scopeArrayListsTheRequiredPackageFirstAndMatchesHookScope() {
        val items = xml(File(main, "res/values/xposed_scope.xml")).getElementsByTagName("item")
        val listed = (0 until items.length).map { items.item(it).textContent.trim() }

        assertThat(listed.first()).isEqualTo("com.android.phone")
        assertThat(listed).containsExactlyElementsIn(HookScope.allPackages).inOrder()
    }

    @Test
    fun scopeArrayIncludesTheOptionalScopesButNoCellBroadcast() {
        val text = File(main, "res/values/xposed_scope.xml").readText()

        assertThat(text).contains("<item>android</item>")
        assertThat(text).doesNotContain("cellbroadcast")
        assertThat(text).contains("euicc")
    }

    @Test
    fun xposedInitNamesTheEntryClassOnItsOwnLine() {
        val lines = File(main, "assets/xposed_init").readLines().map { it.trim() }.filter { it.isNotEmpty() }

        assertThat(lines).containsExactly("dev.nightjar.mast.hook.entry.ModuleEntry")
        assertThat(File(main, "kotlin/dev/nightjar/mast/hook/entry/ModuleEntry.kt").exists()).isTrue()
    }

    @Test
    fun stubProjectsStayCompileOnly() {
        val build = File("build.gradle.kts").readText()

        assertThat(build).contains("compileOnly(project(\":xposed-stubs\"))")
        assertThat(build).contains("compileOnly(project(\":hiddenapi-stubs\"))")
        assertThat(build).doesNotContain("implementation(project(\":xposed-stubs\"))")
        assertThat(build).doesNotContain("implementation(project(\":hiddenapi-stubs\"))")
    }
}
