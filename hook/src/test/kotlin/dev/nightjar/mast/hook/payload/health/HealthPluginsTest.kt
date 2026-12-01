package dev.nightjar.mast.hook.payload.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.entry.HookScope
import org.junit.Test

class HealthPluginsTest {
    private val plugins = listOf(PhoneHealthPlugin(), SystemHealthPlugin(), LpaHealthPlugin(), QcrilTunnelHealthPlugin(), SubsysHealthPlugin())

    @Test
    fun everyScopeHasOneHealthPlugin() {
        assertThat(plugins.map { it.scope }).containsExactlyElementsIn(HookScope.entries)
    }

    @Test
    fun idsAreValidAndUnique() {
        assertThat(plugins.all { HookPlugin.ID_PATTERN.matches(it.id) }).isTrue()
        assertThat(plugins.map { it.id }.toSet()).hasSize(plugins.size)
    }

    @Test
    fun healthPluginsMatchEveryDevice() {
        val unknown = DeviceInfo("", "", "", "")

        assertThat(plugins.all { it.matches(unknown, 34) }).isTrue()
    }
}
