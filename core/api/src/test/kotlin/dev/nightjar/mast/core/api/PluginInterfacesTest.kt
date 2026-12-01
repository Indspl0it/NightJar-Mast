package dev.nightjar.mast.core.api

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import java.lang.reflect.Modifier

class PluginInterfacesTest {

    private val plugInInterfaces: List<Class<*>> =
        listOf(Analyzer::class.java, ActionPlugin::class.java, Trigger::class.java)

    @Test
    fun coreApiExposesThePlugInInterfacesAsPlugIns() {
        for (type in plugInInterfaces) {
            assertThat(type.isInterface).isTrue()
            assertThat(Plugin::class.java.isAssignableFrom(type)).isTrue()
        }
    }

    @Test
    fun eventBusIsAnInterfaceButNotAPlugIn() {
        assertThat(EventBus::class.java.isInterface).isTrue()
        assertThat(Plugin::class.java.isAssignableFrom(EventBus::class.java)).isFalse()
    }

    @Test
    fun noPlugInInterfaceHoldsACentralList() {
        for (type in plugInInterfaces) {
            val staticFields = type.declaredFields.filter { Modifier.isStatic(it.modifiers) }
            assertThat(staticFields).isEmpty()
            assertThat(type.declaredClasses.map { it.simpleName }).doesNotContain("Companion")
        }
    }

    @Test
    fun plugInsAreCollectedAsASetOfTheInterfaceType() {
        // A Hilt @IntoSet binding gives the consumer a Set of the interface type. This is that set.
        val contributed: Set<Trigger> = setOf(TestTrigger("night_schedule"), TestTrigger("home_place"))

        assertThat(contributed.map { it.meta.id }).containsExactly("night_schedule", "home_place")
        assertThat(contributed.all { CORE_API_LEVEL in it.meta.apiLevels }).isTrue()
    }

    private class TestTrigger(id: String) : Trigger {
        override val meta: PluginMeta = PluginMeta(
            id = id,
            version = 1,
            apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
            requires = emptySet(),
            provides = emptySet(),
        )
        override val kind: TriggerKind = TriggerKind.MANUAL

        override fun states(): Flow<TriggerState> = flowOf(TriggerState.inactive("trigger_off"))
    }
}
