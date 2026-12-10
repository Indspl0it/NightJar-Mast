package dev.nightjar.mast.hook.plugins.aosp.ims

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import nightjar.contract.v1.PolicySnapshot
import org.junit.After
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for `com.android.ims.ImsManager`: one instance per SIM slot. */
class FakeImsManager(@Suppress("unused") private val mPhoneId: Int) {
    val wfc = CopyOnWriteArrayList<Boolean>()
    val volte = CopyOnWriteArrayList<Boolean>()
    val nonPersistent = CopyOnWriteArrayList<Boolean>()

    fun setWfcSetting(enabled: Boolean) {
        wfc += enabled
    }

    fun setEnhanced4gLteModeSetting(enabled: Boolean) {
        volte += enabled
    }

    fun setWfcNonPersistent(enabled: Boolean, @Suppress("UNUSED_PARAMETER") mode: Int) {
        nonPersistent += enabled
    }
}

/** Stands in for the phone service binder object. */
class FakePhoneInterface {
    fun setVoWiFiSettingEnabled(@Suppress("UNUSED_PARAMETER") subId: Int, @Suppress("UNUSED_PARAMETER") enabled: Boolean) = Unit

    fun setAdvancedCallingSettingEnabled(@Suppress("UNUSED_PARAMETER") subId: Int, @Suppress("UNUSED_PARAMETER") enabled: Boolean) = Unit

    fun setVoWiFiNonPersistent(
        @Suppress("UNUSED_PARAMETER") subId: Int,
        @Suppress("UNUSED_PARAMETER") enabled: Boolean,
        @Suppress("UNUSED_PARAMETER") mode: Int,
    ) = Unit
}

/** Stands in for the subscription database manager. */
class FakeSubscriptionDatabase {
    val wfc = CopyOnWriteArrayList<Pair<Int, Int>>()
    val volte = CopyOnWriteArrayList<Pair<Int, Int>>()

    fun setWifiCallingEnabled(subId: Int, value: Int) {
        wfc += subId to value
    }

    fun setEnhanced4GModeEnabled(subId: Int, value: Int) {
        volte += subId to value
    }
}

class ImsSettingGuardPluginTest {
    private val h = Harness()
    private val attached = CopyOnWriteArrayList<String>()
    private val appliers = CopyOnWriteArrayList<(PolicySnapshot) -> Unit>()
    private val logs = LinkedBlockingQueue<String>()

    @Volatile
    private var uid = 1001

    private val sim1 = FakeImsManager(0)
    private val sim2 = FakeImsManager(1)
    private val phone = FakePhoneInterface()
    private val db = FakeSubscriptionDatabase()

    private fun method(type: Class<*>, name: String): Method = type.declaredMethods.single { it.name == name }

    private val setWfc = method(FakeImsManager::class.java, "setWfcSetting")
    private val setVolte = method(FakeImsManager::class.java, "setEnhanced4gLteModeSetting")
    private val setNonPersistent = method(FakeImsManager::class.java, "setWfcNonPersistent")
    private val entryWfc = method(FakePhoneInterface::class.java, "setVoWiFiSettingEnabled")
    private val dbWfc = method(FakeSubscriptionDatabase::class.java, "setWifiCallingEnabled")
    private val dbVolte = method(FakeSubscriptionDatabase::class.java, "setEnhanced4GModeEnabled")

    private fun plugin(imsManager: String = FakeImsManager::class.java.name) = ImsSettingGuardPlugin(
        targets = ImsSettingGuardPlugin.Targets(
            imsManager = imsManager,
            phoneInterface = FakePhoneInterface::class.java.name,
            subscriptionDatabase = FakeSubscriptionDatabase::class.java.name,
        ),
        attach = { attached += it },
        registerPolicy = { appliers += it },
        callingUid = { uid },
        // Subscription 10 is on slot 0, 11 on slot 1; any other is not active.
        slotOfSubscription = { subId -> if (subId in 10..11) subId - 10 else -1 },
        log = { logs += it },
    )

    private fun start() = h.start(plugin())

    private fun policy(version: Long, vararg params: Pair<String, String>) {
        val snapshot = PolicySnapshot(
            version = version,
            hooks = listOf(
                PolicySnapshot.HookPolicy(
                    hook_id = ImsSettingGuardPlugin.ID,
                    mode = PolicySnapshot.Mode.MODE_OBSERVE,
                    params = params.map { PolicySnapshot.Param(key = it.first, value_ = it.second) },
                ),
            ),
        )
        appliers.forEach { it(snapshot) }
    }

    private fun holdWifiCallingOff() = policy(
        1,
        "hold.wfc.0.volte_vowifi_kill@0" to "0",
        "hold.wfc.1.volte_vowifi_kill@1" to "0",
        "hold.volte.1.volte_vowifi_kill@1" to "0",
        ImsGuardPolicy.WRITER_UIDS to "0,10234",
    )

    private fun wfc(manager: FakeImsManager, on: Boolean) {
        h.backend.invoke(setWfc, manager, arrayOf(on)) { a -> manager.setWfcSetting(a[0] as Boolean) }
    }

    private fun volte(manager: FakeImsManager, on: Boolean) {
        h.backend.invoke(setVolte, manager, arrayOf(on)) { a -> manager.setEnhanced4gLteModeSetting(a[0] as Boolean) }
    }

    /** A write through the phone service binder, as NightJar's root helper or another app makes it. */
    private fun binderWfc(manager: FakeImsManager, on: Boolean) {
        h.backend.invoke(entryWfc, phone, arrayOf(10 + 0, on)) { _ -> wfc(manager, on) }
    }

    /** The next line about a write. The lines about a change of the holds have their own test. */
    private fun nextLog(): String? {
        while (true) {
            val line = logs.poll(2, TimeUnit.SECONDS) ?: return null
            if (!line.startsWith("holds ")) return line
        }
    }

    @Test
    fun eachChangeOfTheHoldsIsLoggedOnceInThePhoneProcess() {
        start()
        holdWifiCallingOff()
        // The same holds again (a push of another hook, an app restart) log nothing.
        holdWifiCallingOff()
        policy(2)

        val lines = logs.toList()
        assertThat(lines).containsExactly(
            "holds volte.1=0 wfc.0=0 wfc.1=0 writers=0,10234",
            "holds none writers=",
        ).inOrder()
    }

    @After
    fun clearPolicy() {
        ImsGuardPolicy.apply(PolicySnapshot(version = 1))
    }

    @Test
    fun hooksEverySetterAndTheWriterEntriesInThePhoneProcessOnly() {
        start()
        assertThat(h.backend.installed.map { it.first }).containsAtLeast(setWfc, setVolte, setNonPersistent, entryWfc, dbWfc, dbVolte)
        assertThat(attached).containsExactly(ImsSettingGuardPlugin.ID)

        val other = Harness()
        other.start(plugin(), packageName = "android")
        assertThat(other.backend.installed).isEmpty()
    }

    @Test
    fun withoutAHoldEveryWritePasses() {
        start()
        policy(1)

        wfc(sim1, true)
        volte(sim1, true)

        assertThat(sim1.wfc).containsExactly(true)
        assertThat(sim1.volte).containsExactly(true)
    }

    @Test
    fun aPhoneWriteThatTurnsAHeldSettingBackOnIsDroppedAndLogged() {
        start()
        holdWifiCallingOff()

        wfc(sim1, true)

        assertThat(sim1.wfc).isEmpty()
        val line = nextLog()
        assertThat(line).startsWith("blocked wfc slot=0 value=true held=false caller=")
        assertThat(line).endsWith("from=in-process")
    }

    @Test
    fun aWriteThatKeepsTheHeldValuePasses() {
        start()
        holdWifiCallingOff()

        wfc(sim1, false)

        assertThat(sim1.wfc).containsExactly(false)
    }

    @Test
    fun eachSimSlotAndSettingIsHeldOnItsOwn() {
        start()
        holdWifiCallingOff()

        // VoLTE is held only on slot 1.
        volte(sim1, true)
        volte(sim2, true)

        assertThat(sim1.volte).containsExactly(true)
        assertThat(sim2.volte).isEmpty()
    }

    @Test
    fun nightJarsOwnWriteThroughThePhoneServicePasses() {
        start()
        holdWifiCallingOff()

        // The root helper (uid 0) reverts the setting: the guard lets it through.
        uid = 0
        binderWfc(sim1, true)

        assertThat(sim1.wfc).containsExactly(true)
    }

    @Test
    fun anotherAppsWriteThroughThePhoneServiceIsDroppedWithItsUid() {
        start()
        holdWifiCallingOff()

        uid = 1000
        binderWfc(sim1, true)

        assertThat(sim1.wfc).isEmpty()
        assertThat(nextLog()).endsWith("from=uid=1000")
    }

    @Test
    fun theWriterMarkEndsWithTheBinderCall() {
        start()
        holdWifiCallingOff()

        uid = 0
        binderWfc(sim1, false)
        // A later in-process write on the same thread is no NightJar write.
        wfc(sim1, true)

        assertThat(sim1.wfc).containsExactly(false)
    }

    @Test
    fun aNonPersistentTurnOnIsDroppedAndATurnOffPasses() {
        start()
        holdWifiCallingOff()

        h.backend.invoke(setNonPersistent, sim1, arrayOf(true, 1)) { a -> sim1.setWfcNonPersistent(a[0] as Boolean, a[1] as Int) }
        h.backend.invoke(setNonPersistent, sim1, arrayOf(false, 1)) { a -> sim1.setWfcNonPersistent(a[0] as Boolean, a[1] as Int) }

        assertThat(sim1.nonPersistent).containsExactly(false)
    }

    @Test
    fun aDirectDatabaseWriteIsDroppedUnlessItKeepsTheHeldValue() {
        start()
        holdWifiCallingOff()

        h.backend.invoke(dbWfc, db, arrayOf(10, 1)) { a -> db.setWifiCallingEnabled(a[0] as Int, a[1] as Int) }
        h.backend.invoke(dbWfc, db, arrayOf(10, -1)) { a -> db.setWifiCallingEnabled(a[0] as Int, a[1] as Int) }
        h.backend.invoke(dbWfc, db, arrayOf(10, 0)) { a -> db.setWifiCallingEnabled(a[0] as Int, a[1] as Int) }
        // A subscription that is not active has no slot: the guard does not touch it.
        h.backend.invoke(dbWfc, db, arrayOf(99, 1)) { a -> db.setWifiCallingEnabled(a[0] as Int, a[1] as Int) }
        // VoLTE is not held on slot 0.
        h.backend.invoke(dbVolte, db, arrayOf(10, 1)) { a -> db.setEnhanced4GModeEnabled(a[0] as Int, a[1] as Int) }

        assertThat(db.wfc).containsExactly(10 to 0, 99 to 1).inOrder()
        assertThat(db.volte).containsExactly(10 to 1)
        assertThat(nextLog()).startsWith("blocked wfc slot=0 value=stored:1 held=false")
    }

    @Test
    fun theNextSnapshotWithoutTheHoldReleasesIt() {
        start()
        holdWifiCallingOff()
        policy(2, ImsGuardPolicy.WRITER_UIDS to "0")

        wfc(sim1, true)

        assertThat(sim1.wfc).containsExactly(true)
    }

    @Test
    fun aMissingImsManagerLeavesTheOtherTargetsWorking() {
        h.start(plugin(imsManager = "com.example.NoSuchImsManager"))

        assertThat(h.backend.installed.map { it.first }).containsAtLeast(entryWfc, dbWfc, dbVolte)
        assertThat(h.backend.installed.map { it.first }).containsNoneOf(setWfc, setVolte)
        assertThat(attached).containsExactly(ImsSettingGuardPlugin.ID)
    }

    @Test
    fun policyParsingIgnoresMalformedHoldsAndResolvesConflictsByOwnerOrder() {
        val holds = ImsGuardPolicy.holdsOf(
            PolicySnapshot(
                version = 1,
                hooks = listOf(
                    PolicySnapshot.HookPolicy(
                        hook_id = ImsSettingGuardPlugin.ID,
                        params = listOf(
                            PolicySnapshot.Param("hold.wfc.0.b_owner", "1"),
                            PolicySnapshot.Param("hold.wfc.0.a_owner", "0"),
                            PolicySnapshot.Param("hold.wfc.x.a_owner", "0"),
                            PolicySnapshot.Param("hold.nope.0.a_owner", "0"),
                            PolicySnapshot.Param("hold.volte.0.", "0"),
                            PolicySnapshot.Param("hold.volte.0.a_owner", "yes"),
                            PolicySnapshot.Param("hold.volte.99.a_owner", "0"),
                            PolicySnapshot.Param(ImsGuardPolicy.WRITER_UIDS, "0, 10234,-5,x"),
                        ),
                    ),
                ),
            ),
        )

        assertThat(holds.held).containsExactly(ImsSetting.WIFI_CALLING to 0, false)
        assertThat(holds.writerUids).containsExactly(0, 10234)
    }

    @Test
    fun callerSkipsTheHookMachineryAndTheSetters() {
        val frames = arrayOf(
            StackTraceElement("dev.nightjar.mast.hook.core.SafeHook", "before", null, 1),
            StackTraceElement(ImsSettingGuardPlugin.IMS_MANAGER, "setWfcSetting", null, 1),
            StackTraceElement("com.android.simsettings.demands.carriercustom.AirplaneModeChangeReceiver", "onReceive", null, 1),
        )

        assertThat(ImsSettingGuardPlugin.callerOf(frames))
            .isEqualTo("com.android.simsettings.demands.carriercustom.AirplaneModeChangeReceiver.onReceive")
        assertThat(ImsSettingGuardPlugin.callerOf(emptyArray())).isEqualTo("unknown")
    }
}
