package dev.nightjar.mast.hook.payload.ipc

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookFrame
import dev.nightjar.mast.hook.core.HookPhase
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.entry.HookScope
import org.junit.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method

class ProcessReadyPluginTest {
    private class Sink : HookSink {
        val hooked = mutableListOf<Pair<Member, HookCallback>>()
        val unresolved = mutableListOf<Pair<String, String>>()
        override val hookId: String = ProcessReadyPlugin.ID

        override fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): Method? = null

        override fun findConstructor(className: String, vararg parameterTypes: Any): Constructor<*>? = null

        override fun safeHook(target: Member, callback: HookCallback): Boolean {
            hooked += target to callback
            return true
        }

        override fun background(work: () -> Unit): Boolean {
            work()
            return true
        }

        override fun markUnresolved(target: String, reason: String) {
            unresolved += target to reason
        }

        override fun markActive(target: String) = Unit
    }

    private class Frame(override val method: Member) : HookFrame {
        override val thisObject: Any? = null
        override val args: Array<Any?> = emptyArray()
        override val result: Any? = null
        override val throwable: Throwable? = null

        override fun setResult(value: Any?) = Unit

        override fun setArg(index: Int, value: Any?) = Unit
    }

    private var ready = 0
    private val sink = Sink()

    private fun plugin(scope: HookScope) = ProcessReadyPlugin(scope) { ready++ }

    @Test
    fun aProcessOtherThanTheSystemServerHooksTheApplicationCreation() {
        plugin(HookScope.PHONE).install(javaClass.classLoader!!, sink)

        assertThat(sink.hooked).isNotEmpty()
        assertThat(sink.hooked.map { it.first.name }.toSet()).containsExactly("callApplicationOnCreate")
        assertThat(sink.unresolved).isEmpty()
    }

    @Test
    fun theReadyEventComesAfterTheHookedMethodAndNotBefore() {
        plugin(HookScope.PHONE).install(javaClass.classLoader!!, sink)
        val (member, callback) = sink.hooked.first()
        val frame = Frame(member)

        callback.before(HookCall(frame, HookPhase.BEFORE))
        assertThat(ready).isEqualTo(0)

        callback.after(HookCall(frame, HookPhase.AFTER))
        assertThat(ready).isEqualTo(1)
    }

    @Test
    fun theSystemServerWithoutTheActivityManagerClassReportsItUnresolved() {
        plugin(HookScope.SYSTEM).install(javaClass.classLoader!!, sink)

        assertThat(sink.hooked).isEmpty()
        assertThat(sink.unresolved.map { it.first })
            .containsExactly("com.android.server.am.ActivityManagerService#systemReady")
    }

    @Test
    fun everyScopeHasExactlyOnePlugInObjectWithTheSameId() {
        val objects = listOf(
            SystemProcessReady,
            PhoneProcessReady,
            LpaProcessReady,
            QcrilTunnelProcessReady,
            SubsysProcessReady,
        )

        assertThat(objects.map { it.scope }).containsExactlyElementsIn(HookScope.entries)
        assertThat(objects.map { it.id }.toSet()).containsExactly(ProcessReadyPlugin.ID)
        assertThat(PhoneProcessReady.matches(DeviceInfo("", "", "", ""), 34)).isTrue()
    }
}
