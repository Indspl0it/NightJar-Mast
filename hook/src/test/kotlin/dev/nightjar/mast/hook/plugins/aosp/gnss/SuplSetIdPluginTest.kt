package dev.nightjar.mast.hook.plugins.aosp.gnss

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import nightjar.contract.v1.PolicySnapshot
import org.junit.After
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList

/** Stands in for the framework's network-initiated handler. */
open class FakeNiHandler(@Volatile var emergency: Boolean = false) {
    open fun getInEmergency(): Boolean = emergency
}

/** A handler whose emergency flag cannot be read: the call throws. */
class ThrowingNiHandler : FakeNiHandler() {
    override fun getInEmergency(): Boolean = error("The flag cannot be read.")
}

/** Stands in for the system server's GNSS location provider. */
class FakeGnssProvider(handler: FakeNiHandler?) {
    @Suppress("unused")
    private val mNIHandler: FakeNiHandler? = handler

    val answered = CopyOnWriteArrayList<Int>()

    fun onRequestSetID(flags: Int) {
        answered += flags
    }
}

class SuplSetIdPluginTest {
    private val h = Harness()
    private val attached = CopyOnWriteArrayList<String>()
    private val appliers = CopyOnWriteArrayList<(PolicySnapshot) -> Unit>()
    private val handler = FakeNiHandler()
    private val provider = FakeGnssProvider(handler)

    private val target: Method = FakeGnssProvider::class.java.declaredMethods.single { it.name == "onRequestSetID" }

    private fun plugin(targetClass: String = FakeGnssProvider::class.java.name) = SuplSetIdPlugin(
        targetClass = targetClass,
        attach = { attached += it },
        registerPolicy = { appliers += it },
    )

    private fun start() = h.start(plugin(), packageName = "android")

    private fun policy(version: Long, value: String?) {
        val params = value?.let { listOf(PolicySnapshot.Param(key = SetIdPolicy.PARAM, value_ = it)) }.orEmpty()
        val snapshot = PolicySnapshot(
            version = version,
            hooks = listOf(
                PolicySnapshot.HookPolicy(
                    hook_id = SuplSetIdPlugin.ID,
                    mode = PolicySnapshot.Mode.MODE_OBSERVE,
                    params = params,
                ),
            ),
        )
        appliers.forEach { it(snapshot) }
    }

    private fun request(on: FakeGnssProvider = provider, flags: Int) {
        h.backend.invoke(target, on, arrayOf(flags)) { a -> on.onRequestSetID(a[0] as Int) }
    }

    @After
    fun clearPolicy() {
        SetIdPolicy.apply(PolicySnapshot(version = 1))
    }

    @Test
    fun hooksTheSetIdRequestInTheSystemServerOnly() {
        start()
        assertThat(h.backend.installed.map { it.first }).containsExactly(target)
        assertThat(attached).containsExactly(SuplSetIdPlugin.ID)

        val other = Harness()
        other.start(plugin())
        assertThat(other.backend.installed).isEmpty()
    }

    @Test
    fun withoutTheHoldTheStockFlagsPass() {
        start()
        policy(1, null)

        request(flags = 1)

        assertThat(provider.answered).containsExactly(1)
    }

    @Test
    fun theHoldAsksForNoSetId() {
        start()
        policy(1, SetIdPolicy.WITHHOLD)

        request(flags = 1)
        request(flags = 2)

        assertThat(provider.answered).containsExactly(0, 0).inOrder()
    }

    @Test
    fun theHoldGoesOffWithTheNextSnapshot() {
        start()
        policy(1, SetIdPolicy.WITHHOLD)
        policy(2, "other")

        request(flags = 1)

        assertThat(provider.answered).containsExactly(1)
    }

    @Test
    fun aMissingMethodInstallsNothing() {
        h.start(plugin(targetClass = "com.example.NoSuchProvider"), packageName = "android")

        assertThat(h.backend.installed).isEmpty()
        assertThat(attached).isEmpty()
    }
}
