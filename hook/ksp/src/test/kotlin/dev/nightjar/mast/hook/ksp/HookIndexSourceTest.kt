package dev.nightjar.mast.hook.ksp

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HookIndexSourceTest {

    @Test
    fun indexHasTheFixedNameAndStartSignatureTheEntryLoads() {
        val source = HookIndexSource.render(emptyList())

        assertThat(source).contains("package dev.nightjar.mast.hook.core\n")
        assertThat(source).contains("public class GeneratedHookIndex {")
        assertThat(source).contains("public fun start(packageName: String, classLoader: ClassLoader) {")
        assertThat(source).contains("HookProcess.start(packageName, classLoader, PLUGINS)")
    }

    @Test
    fun noPluginsGivesAnEmptyList() {
        val source = HookIndexSource.render(emptyList())

        assertThat(source).contains("public val PLUGINS: List<HookPluginEntry> = emptyList()")
    }

    @Test
    fun classesAreCreatedWithTheirConstructorAndObjectsAreReferenced() {
        val source = HookIndexSource.render(
            listOf(
                HookIndexSource.Entry("dev.nightjar.mast.hook.plugins.KeylogHook", isObject = false),
                HookIndexSource.Entry("dev.nightjar.mast.hook.plugins.PagingHook", isObject = true),
            ),
        )

        assertThat(source).contains(
            "HookPluginEntry(\"dev.nightjar.mast.hook.plugins.KeylogHook\") { dev.nightjar.mast.hook.plugins.KeylogHook() },",
        )
        assertThat(source).contains(
            "HookPluginEntry(\"dev.nightjar.mast.hook.plugins.PagingHook\") { dev.nightjar.mast.hook.plugins.PagingHook },",
        )
    }

    @Test
    fun outputIsSortedAndFreeOfDuplicatesSoBuildsAreReproducible() {
        val b = HookIndexSource.Entry("b.Second", isObject = false)
        val a = HookIndexSource.Entry("a.First", isObject = false)

        val first = HookIndexSource.render(listOf(b, a, b))
        val second = HookIndexSource.render(listOf(a, b))

        assertThat(first).isEqualTo(second)
        assertThat(first.indexOf("a.First")).isLessThan(first.indexOf("b.Second"))
        assertThat(Regex("b\\.Second\\(\\)").findAll(first).count()).isEqualTo(1)
    }

    @Test
    fun keywordSegmentsAreBackQuoted() {
        assertThat(HookIndexSource.escapeQualifiedName("dev.nightjar.mast.hook.plugins.in.object.Fine"))
            .isEqualTo("dev.nightjar.mast.hook.plugins.`in`.`object`.Fine")
        assertThat(HookIndexSource.escapeQualifiedName("a.b.Plain")).isEqualTo("a.b.Plain")
    }

    @Test
    fun nestedClassesKeepTheirOuterClassInTheReference() {
        val source = HookIndexSource.render(listOf(HookIndexSource.Entry("a.Outer.Inner", isObject = false)))

        assertThat(source).contains("{ a.Outer.Inner() }")
    }
}
