package dev.nightjar.mast.hook.plugins.oplus.subsys

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.entry.HookScopeData
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method

class OplusSubsysPluginTest {
    private class Sink : HookSink {
        val unresolved = mutableListOf<Pair<String, String>>()
        val active = mutableListOf<String>()
        override val hookId: String = OplusSubsysPlugin.ID

        override fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): Method? = null

        override fun findConstructor(className: String, vararg parameterTypes: Any): Constructor<*>? = null

        override fun safeHook(target: Member, callback: HookCallback): Boolean = false

        override fun background(work: () -> Unit): Boolean {
            work()
            return true
        }

        override fun markUnresolved(target: String, reason: String) {
            unresolved += target to reason
        }

        override fun markActive(target: String) {
            active += target
        }
    }

    private val sink = Sink()
    private val registry = HookCommandRegistry()
    private var applier: ((PolicySnapshot) -> Unit)? = null
    private val calls = mutableListOf<Pair<String, String>>()
    private val present = mutableSetOf<String>()
    private val attached = mutableListOf<String>()

    private val plugin = OplusSubsysPlugin(
        registry = registry,
        callerFor = { _, factory, method ->
            calls += factory to method
            SubsysRadioCaller { SubsysCallResult.NotSent("test") }
        },
        hasFactory = { _, name -> name in present },
        registerPolicy = { applier = it },
        attach = { id -> attached += id; true },
    )

    private fun send(names: String?) {
        val params = if (names == null) emptyList() else listOf(PolicySnapshot.Param("radio_factory", names))
        applier!!(
            PolicySnapshot(
                version = 1,
                hooks = listOf(
                    PolicySnapshot.HookPolicy(
                        hook_id = OplusSubsysPlugin.ID,
                        mode = PolicySnapshot.Mode.MODE_OBSERVE,
                        params = params,
                    ),
                ),
            ),
        )
    }

    private fun install() = plugin.install(javaClass.classLoader!!, sink)

    @Test
    fun theInstallPutsTheHookInTheChannelManifestSoTheAppSeesIt() {
        install()

        // Without this the app lists no subsys hook and reads the OEM radio capabilities as unresolved.
        assertThat(attached).containsExactly(OplusSubsysPlugin.ID)
    }

    @Test
    fun theCommandIsNotRegisteredBeforeTheProfileNamesArrive() {
        install()

        assertThat(registry.kinds()).isEmpty()
        assertThat(sink.unresolved).isEmpty()
    }

    @Test
    fun theFirstFactoryThatIsInTheProcessRegistersTheCommand() {
        present += "com.example.NewFactory"
        install()

        send("com.example.OldFactory#getRadio|com.example.NewFactory#radioOf")

        assertThat(registry.kinds()).containsExactly(SubsysCommandHandler.KIND_SUBSYS_RADIO)
        assertThat(calls).containsExactly("com.example.NewFactory" to "radioOf")
        assertThat(sink.unresolved.map { it.first }).containsExactly("com.example.OldFactory#getRadio")
        assertThat(sink.active).containsExactly("com.example.NewFactory#radioOf")
    }

    @Test
    fun everyNameThatIsNotInTheProcessIsReported() {
        install()

        send("com.example.OldFactory#getRadio|com.example.OtherFactory#getRadio")

        assertThat(registry.kinds()).isEmpty()
        assertThat(sink.unresolved.map { it.first })
            .containsExactly("com.example.OldFactory#getRadio", "com.example.OtherFactory#getRadio")
        assertThat(sink.unresolved.map { it.second }.toSet()).containsExactly("radio factory not found")
        assertThat(sink.active).isEmpty()
    }

    @Test
    fun aProfileWithoutNamesIsReportedOnce() {
        install()

        send(null)
        send(null)

        assertThat(sink.unresolved).containsExactly("oplus_subsys_radio.radio_factory" to "the device profile names no radio factory")
    }

    @Test
    fun namesThatArriveAfterAnEmptySnapshotRegisterTheCommand() {
        present += "com.example.NewFactory"
        install()
        send(null)

        send("com.example.NewFactory#radioOf")

        assertThat(registry.kinds()).containsExactly(SubsysCommandHandler.KIND_SUBSYS_RADIO)
    }

    @Test
    fun aRegisteredPluginIgnoresLaterSnapshots() {
        present += "com.example.NewFactory"
        install()
        send("com.example.NewFactory#radioOf")

        send("com.example.OtherFactory#getRadio")

        assertThat(calls).hasSize(1)
        assertThat(sink.unresolved).isEmpty()
    }

    private fun pluginFor(json: String): OplusSubsysPlugin {
        val data = HookScopeData.parse(json)
        return OplusSubsysPlugin(
            registry = registry,
            callerFor = { _, _, _ -> SubsysRadioCaller { SubsysCallResult.NotSent("test") } },
            registerPolicy = { applier = it },
            armedFor = { device -> data.armsHook(OplusSubsysPlugin.ID, device) },
        )
    }

    @Test
    fun isArmedOnlyForTheMakersOfTheProfilesThatSendItsItems() {
        val armed = pluginFor(MAKERS)

        assertThat(armed.matches(DeviceInfo("OnePlus", "OnePlus", "m", "d"), 35)).isTrue()
        assertThat(armed.matches(DeviceInfo("x", " oneplus ", "x", ""), 35)).isTrue()
        assertThat(armed.matches(DeviceInfo("Google", "google", "m", "d"), 35)).isFalse()
        assertThat(armed.matches(DeviceInfo("OPPO", "oppo", "m", "d"), 35)).isFalse()
        assertThat(pluginFor("""{"format":1}""").matches(DeviceInfo("OnePlus", "OnePlus", "m", "d"), 35)).isFalse()
    }

    @Test
    fun aNewBrandOnlyNeedsItsMakerInTheProfileData() {
        val withNewBrand = pluginFor(MAKERS.replace("\"OnePlus\"", "\"OnePlus\", \"OPPO\""))

        assertThat(withNewBrand.matches(DeviceInfo("OPPO", " oppo ", "x", ""), 35)).isTrue()
    }

    @Test
    fun theDefaultPluginReadsTheProfileDataOfTheModule() {
        // The test asset has the OnePlus profile; a maker with no profile does not arm the plug-in.
        assertThat(plugin.matches(DeviceInfo("OnePlus", "OnePlus", "m", "d"), 35)).isTrue()
        assertThat(plugin.matches(DeviceInfo("Google", "google", "m", "d"), 35)).isFalse()
    }

    private companion object {
        const val MAKERS = """{"format":1,"hook_makers":{"oplus_subsys_radio":["OnePlus"]}}"""
    }

    @Test
    fun runsOnlyInTheSubsysScope() {
        assertThat(plugin.scope).isEqualTo(HookScope.OEM_SERVICE)
    }

    @Test
    fun aFactoryCheckThatThrowsCountsAsNotFound() {
        val throwing = OplusSubsysPlugin(
            registry = registry,
            callerFor = { _, _, _ -> SubsysRadioCaller { SubsysCallResult.NotSent("test") } },
            hasFactory = { _, _ -> throw IllegalStateException() },
            registerPolicy = { applier = it },
        )
        throwing.install(javaClass.classLoader!!, sink)

        send("com.example.NewFactory#radioOf")

        assertThat(registry.kinds()).isEmpty()
        assertThat(sink.unresolved.map { it.first }).containsExactly("com.example.NewFactory#radioOf")
    }

    @Test
    fun theRealFactoryCheckFindsNoFactoryOnTheJvm() {
        assertThat(OplusSubsysPlugin.hasRadioFactory(javaClass.classLoader!!, "com.example.NoSuchFactory")).isFalse()
        assertThat(OplusSubsysPlugin.hasRadioFactory(javaClass.classLoader!!, "java.lang.String")).isTrue()
    }
}
