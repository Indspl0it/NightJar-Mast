package dev.nightjar.mast.detection.analyzers

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import org.junit.Test
import java.io.File

/**
 * Every Kotlin analyzer class that exists has a Hilt module in its package that puts it in the
 * Kotlin analyzer map under its descriptor ID. Without the module the descriptor runs with no
 * implementation and the analyzer never makes a finding in the app.
 */
class KotlinAnalyzerBindingsTest {

    private data class Bound(val descriptorId: String, val className: String)

    private val bound: List<Bound> by lazy {
        File("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .map { AnalyzerDescriptorYaml.decode(it.readText()) }
            .mapNotNull { d ->
                val implementation = d.implementation ?: return@mapNotNull null
                if (!implementation.startsWith(KOTLIN_PREFIX)) return@mapNotNull null
                Bound(d.id, implementation.removePrefix(KOTLIN_PREFIX))
            }
            .filter { classExists(it.className) }
    }

    @Test
    fun `each existing Kotlin analyzer has a module with its descriptor ID as the map key`() {
        assertThat(bound).isNotEmpty()
        for (analyzer in bound) {
            val moduleName = analyzer.className.removeSuffix("Analyzer") + "Module"
            assertWithMessage("${analyzer.descriptorId}: module $moduleName").that(classExists(moduleName)).isTrue()
            val provider = Class.forName(moduleName).declaredMethods.single { it.isAnnotationPresent(StringKey::class.java) }
            assertWithMessage("${analyzer.descriptorId}: map key")
                .that(provider.getAnnotation(StringKey::class.java)?.value)
                .isEqualTo(analyzer.descriptorId)
        }
    }

    @Test
    fun `the invalid identity and cloned cell analyzers are bound`() {
        assertThat(bound.map { it.descriptorId }).containsAtLeast("invalid_identity", "cloned_cell")
    }

    private fun classExists(name: String): Boolean = try {
        Class.forName(name, false, javaClass.classLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    }

    private companion object {
        const val KOTLIN_PREFIX = "kotlin:"
    }
}
