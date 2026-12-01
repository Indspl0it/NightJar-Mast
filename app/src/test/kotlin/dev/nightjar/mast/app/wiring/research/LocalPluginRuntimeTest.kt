package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.correlation.descriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.research.plugins.LOCAL_PLUGIN_ORIGIN
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LocalPluginRuntimeTest {

    /** Records each scheduler start; the compiled form of a plug-in is "compiled:<id>". */
    private class Harness(private val broken: Set<String> = emptySet()) {
        val launches = mutableListOf<List<String>>()
        val jobs = mutableListOf<Job>()
        val descriptors = mutableMapOf<String, AnalyzerDescriptor>()

        fun runtime(dispatcher: TestDispatcher) = LocalPluginRuntime(
            compile = { d, _ -> if (d.id in broken) null else "compiled:${d.id}" },
            launch = { list ->
                launches += list
                Job().also { jobs += it }
            },
            io = dispatcher,
            parse = { yaml -> descriptors[yaml] },
        )
    }

    private fun plugin(id: String) = descriptor(id, emptyList())

    @Test
    fun registerStartsSchedulerAndReplaceRestartsIt() = runTest {
        val h = Harness()
        val runtime = h.runtime(StandardTestDispatcher(testScheduler))

        runtime.register(plugin("plug_a"), "a", LOCAL_PLUGIN_ORIGIN)
        runtime.register(plugin("plug_b"), "b", LOCAL_PLUGIN_ORIGIN)
        runtime.register(plugin("plug_a"), "a2", LOCAL_PLUGIN_ORIGIN)

        assertThat(h.launches).containsExactly(
            listOf("compiled:plug_a"),
            listOf("compiled:plug_a", "compiled:plug_b"),
            listOf("compiled:plug_a", "compiled:plug_b"),
        ).inOrder()
        assertThat(h.jobs.dropLast(1).all { it.isCancelled }).isTrue()
        assertThat(h.jobs.last().isActive).isTrue()
        assertThat(runtime.running.value).containsExactly("plug_a", "plug_b")
    }

    @Test
    fun unregisterLastPluginStopsScheduler() = runTest {
        val h = Harness()
        val runtime = h.runtime(StandardTestDispatcher(testScheduler))
        runtime.register(plugin("plug_a"), "a", LOCAL_PLUGIN_ORIGIN)

        runtime.unregister("plug_a")
        runtime.unregister("not_there")

        assertThat(h.launches).hasSize(1)
        assertThat(h.jobs.single().isCancelled).isTrue()
        assertThat(runtime.running.value).isEmpty()
    }

    @Test
    fun pluginThatDoesNotCompileIsRefused() = runTest {
        val h = Harness(broken = setOf("plug_bad"))
        val runtime = h.runtime(StandardTestDispatcher(testScheduler))

        val error = runCatching { runtime.register(plugin("plug_bad"), "x", LOCAL_PLUGIN_ORIGIN) }
            .exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(h.launches).isEmpty()
    }

    @Test
    fun loadStoredSkipsBadAndMismatchedPluginsAndKeepsNewerRegistrations() = runTest {
        val h = Harness(broken = setOf("plug_bad"))
        h.descriptors["yaml_a"] = plugin("plug_a")
        h.descriptors["yaml_b"] = plugin("plug_b")
        h.descriptors["yaml_bad"] = plugin("plug_bad")
        h.descriptors["yaml_other"] = plugin("plug_other")
        val runtime = h.runtime(StandardTestDispatcher(testScheduler))
        runtime.register(plugin("plug_a"), "new", LOCAL_PLUGIN_ORIGIN)

        runtime.loadStored(
            listOf(
                "plug_a" to "yaml_a",
                "plug_b" to "yaml_b",
                "plug_bad" to "yaml_bad",
                "plug_x" to "yaml_other",
                "plug_y" to "does not parse",
            ),
        )

        assertThat(runtime.running.value).containsExactly("plug_a", "plug_b")
        assertThat(h.launches.last()).containsExactly("compiled:plug_a", "compiled:plug_b")
    }

    @Test
    fun loadStoredWithNothingUsableStartsNothing() = runTest {
        val h = Harness()
        val runtime = h.runtime(StandardTestDispatcher(testScheduler))

        runtime.loadStored(listOf("plug_y" to "does not parse"))

        assertThat(h.launches).isEmpty()
    }
}
