package dev.nightjar.mast.hook.plugins.aosp.ril

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.FakeClock
import dev.nightjar.mast.hook.core.Harness
import dev.nightjar.mast.hook.core.HookReport
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.plugins.qcom.ril.RilTunnelCallerPlugin
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import nightjar.contract.v1.Source
import org.junit.After
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Stands in for a generated vendor radio interface proxy. No properties: they add public getters. */
class FakeVendorRadioProxy {
    fun asBinder(): Any? = null

    fun setCallback(response: Any?, indication: Any?) = Unit

    fun getInterfaceVersion(): Int = 2

    fun setNrMode(serial: Int, mode: Int): Int = serial + mode

    fun getNrMode(serial: Int): Int = serial

    private fun internalHelper(): Int = 0

    companion object {
        @JvmStatic
        fun staticHelper(): Int = 0
    }
}

/** Stands in for the phone's binder service with the OEM raw request entry point. */
class FakePhoneService {
    fun invokeOemRilRequestRaw(request: ByteArray, response: ByteArray): Int = request.size + response.size

    fun unrelated(): Int = 0
}

/** Stands in for the message tunnel binder service: the request entries and binder plumbing. */
class FakeMsgTunnel {
    fun sendOemRilRequestRaw(request: ByteArray, response: ByteArray, subId: Int): Int = request.size + subId

    fun sendOemRilRequestRawAsync(request: ByteArray, callback: Any?, subId: Int) = Unit

    fun asBinder(): Any? = null

    fun onTransact(code: Int): Boolean = code > 0
}

class RilCallerPluginTest {

    private val clock = FakeClock()
    private val h = Harness(clock)
    private val events = LinkedBlockingQueue<NormalizedEvent>()
    private val attached = CopyOnWriteArrayList<String>()
    private val nameLookups = CopyOnWriteArrayList<Int>()

    @Volatile
    private var caller = Caller(uid = APP_UID, pid = APP_PID)

    @Volatile
    private var nameFails = false

    private val proxy = FakeVendorRadioProxy()
    private val service = FakePhoneService()

    private val proxyTarget = RilTarget(
        FakeVendorRadioProxy::class.java.name,
        ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD,
    )
    private val oemTarget = RilTarget(
        FakePhoneService::class.java.name,
        ModemClientSeen.Channel.CHANNEL_OEM_HOOK,
        setOf("invokeOemRilRequestRaw"),
    )

    private fun plugin(
        targets: List<RilTarget> = listOf(proxyTarget, oemTarget),
        id: String = RilCallerPlugin.ID,
        scope: HookScope = HookScope.PHONE,
        dataItem: String? = null,
    ) = RilCallerPlugin(
        targets = targets,
        callerIds = { caller },
        ownUid = { PHONE_UID },
        packageNameOf = { uid ->
            nameLookups += uid
            if (nameFails) throw IllegalStateException("no package manager")
            "org.example.app"
        },
        attach = { id -> attached += id },
        send = { event -> events += event },
        nanoClock = clock::read,
        elapsedNanos = { ELAPSED },
        wallMillis = { WALL },
        id = id,
        scope = scope,
        dataItem = dataItem,
        registerPolicy = { applier = it },
    )

    private var applier: ((PolicySnapshot) -> Unit)? = null

    private fun sendParams(hookId: String, vararg params: Pair<String, String>) {
        applier!!(
            PolicySnapshot(
                version = 1,
                hooks = listOf(
                    PolicySnapshot.HookPolicy(
                        hook_id = hookId,
                        mode = PolicySnapshot.Mode.MODE_OBSERVE,
                        params = params.map { PolicySnapshot.Param(it.first, it.second) },
                    ),
                ),
            ),
        )
    }

    @After
    fun resetKnownCallers() = RilKnownCallers.reset()

    private fun method(owner: Class<*>, name: String): Method =
        owner.declaredMethods.single { it.name == name }

    private fun callSetNrMode(serial: Int = 3, mode: Int = 4): Any? {
        val m = method(FakeVendorRadioProxy::class.java, "setNrMode")
        return h.backend.invoke(m, proxy, arrayOf(serial, mode)) { args -> proxy.setNrMode(args[0] as Int, args[1] as Int) }
    }

    private fun callGetNrMode(): Any? {
        val m = method(FakeVendorRadioProxy::class.java, "getNrMode")
        return h.backend.invoke(m, proxy, arrayOf(5)) { args -> proxy.getNrMode(args[0] as Int) }
    }

    private fun next(): NormalizedEvent? = events.poll(2, TimeUnit.SECONDS)

    private fun none(): NormalizedEvent? = events.poll(300, TimeUnit.MILLISECONDS)

    @Test
    fun hooksEveryRequestMethodOfTheProxyAndTheOemEntryButNoPlumbing() {
        h.start(plugin())

        val names = h.backend.installed.map { it.first.declaringClass.simpleName + "." + it.first.name }
        assertThat(names).containsExactly(
            "FakeVendorRadioProxy.getNrMode",
            "FakeVendorRadioProxy.setNrMode",
            "FakePhoneService.invokeOemRilRequestRaw",
        )
        assertThat(attached).containsExactly(RilCallerPlugin.ID)
    }

    @Test
    fun foreignCallerIsReportedWithUidPidPackageAndChannel() {
        h.start(plugin())

        callSetNrMode()

        val event = next()
        assertThat(event).isNotNull()
        event!!
        assertThat(event.source).isEqualTo(Source.SOURCE_FW)
        assertThat(event.backend).isEqualTo("hook")
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        assertThat(event.sim).isEqualTo(-1)
        assertThat(event.ts_elapsed_ns).isEqualTo(ELAPSED)
        assertThat(event.ts_wall_ms).isEqualTo(WALL)
        assertThat(event.seq).isEqualTo(1L)
        assertThat(event.modem_client_seen).isEqualTo(
            ModemClientSeen(
                pid = APP_PID,
                uid = APP_UID,
                process_name = "org.example.app",
                channel = ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD,
                allow_listed = false,
            ),
        )
    }

    private val tunnelClass = FakeMsgTunnel::class.java.name
    private val tunnelNames = "$tunnelClass#sendOemRilRequestRaw|$tunnelClass#sendOemRilRequestRawAsync"

    private fun tunnelPlugin() = RilTunnelCallerPlugin(
        plugin(emptyList(), RilCallerPlugin.TUNNEL_ID, HookScope.QCRIL_TUNNEL, RilCallerPlugin.TUNNEL_ITEM),
    )

    /** Gives the tunnel plug-in its entry names and waits until its hooks are in. */
    private fun giveTunnelNames(names: String = tunnelNames) {
        sendParams(RilCallerPlugin.TUNNEL_ID, RilCallerPlugin.TUNNEL_ITEM to names)
        val hooked = h.reporter.awaitReport { it is HookReport.Hooked && it.hookId == RilCallerPlugin.TUNNEL_ID && it.target.endsWith("#sendOemRilRequestRawAsync") }
        assertThat(hooked).isTrue()
    }

    private fun installedNames(): List<String> =
        h.backend.installed.map { it.first.declaringClass.simpleName + "." + it.first.name }

    @Test
    fun phoneTargetsAreTheFrameworkBinderEntryOnly() {
        assertThat(RilCallerPlugin.DEFAULT_TARGETS.map { it.className })
            .containsExactly(RilCallerPlugin.PHONE_INTERFACE_MANAGER)
    }

    @Test
    fun tunnelPluginHasItsOwnIdAndScope() {
        val plugin = RilTunnelCallerPlugin()

        assertThat(plugin.id).isEqualTo(RilCallerPlugin.TUNNEL_ID)
        assertThat(plugin.id).isNotEqualTo(RilCallerPlugin.ID)
        assertThat(plugin.scope).isEqualTo(HookScope.QCRIL_TUNNEL)
        assertThat(RilCallerPlugin().scope).isEqualTo(HookScope.PHONE)
    }

    @Test
    fun inTheTunnelPackageOnlyTheTunnelTargetAttaches() {
        h.start(plugin(), tunnelPlugin(), packageName = TUNNEL_PACKAGE)
        giveTunnelNames()

        assertThat(installedNames()).containsExactly(
            "FakeMsgTunnel.sendOemRilRequestRaw",
            "FakeMsgTunnel.sendOemRilRequestRawAsync",
        )
        assertThat(attached).containsExactly(RilCallerPlugin.TUNNEL_ID)
    }

    @Test
    fun inThePhonePackageTheTunnelPluginDoesNotLoad() {
        h.start(plugin(), tunnelPlugin())

        assertThat(installedNames()).containsExactly(
            "FakeVendorRadioProxy.getNrMode",
            "FakeVendorRadioProxy.setNrMode",
            "FakePhoneService.invokeOemRilRequestRaw",
        )
        assertThat(attached).containsExactly(RilCallerPlugin.ID)
    }

    @Test
    fun appCallingTheTunnelIsReportedOnTheOemHookChannel() {
        h.start(tunnelPlugin(), packageName = TUNNEL_PACKAGE)
        giveTunnelNames()
        val tunnel = FakeMsgTunnel()
        val m = method(FakeMsgTunnel::class.java, "sendOemRilRequestRaw")

        val result = h.backend.invoke(m, tunnel, arrayOf(ByteArray(4), ByteArray(8), 1)) { args ->
            tunnel.sendOemRilRequestRaw(args[0] as ByteArray, args[1] as ByteArray, args[2] as Int)
        }

        assertThat(result).isEqualTo(5)
        val seen = next()?.modem_client_seen
        assertThat(seen?.uid).isEqualTo(APP_UID)
        assertThat(seen?.channel).isEqualTo(ModemClientSeen.Channel.CHANNEL_OEM_HOOK)
    }

    @Test
    fun theTunnelWaitsForTheProfileAndReportsItsNoHookStateUntilThen() {
        h.start(tunnelPlugin(), packageName = TUNNEL_PACKAGE)

        assertThat(h.backend.installed).isEmpty()
        assertThat(attached).isEmpty()
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.hookId }).contains(RilCallerPlugin.TUNNEL_ID)
    }

    @Test
    fun aTunnelNameThatIsNotInTheProcessIsReportedWithItsReason() {
        h.start(tunnelPlugin(), packageName = TUNNEL_PACKAGE)

        sendParams(RilCallerPlugin.TUNNEL_ID, RilCallerPlugin.TUNNEL_ITEM to "com.example.GoneTunnel#sendOemRilRequestRaw|NoMethodName")
        // The plug-in reports the bad name first and the missing class last, so wait for the last one.
        val reported = h.reporter.awaitReport { it is HookReport.Unresolved && it.target == "com.example.GoneTunnel" }

        assertThat(reported).isTrue()
        val unresolved = h.reporter.of<HookReport.Unresolved>().associate { it.target to it.reason }
        assertThat(unresolved["com.example.GoneTunnel"]).isEqualTo("class not found in this process")
        assertThat(unresolved["NoMethodName"]).isEqualTo("not a Class#method name")
        assertThat(attached).isEmpty()
    }

    @Test
    fun aTunnelProfileWithoutNamesIsReported() {
        h.start(tunnelPlugin(), packageName = TUNNEL_PACKAGE)

        sendParams(RilCallerPlugin.TUNNEL_ID, "other" to "x")

        val reported = h.reporter.awaitReport { it is HookReport.Unresolved && it.target.endsWith(".tunnel_entry") }
        assertThat(reported).isTrue()
    }

    @Test
    fun theProfileListOfKnownAppIdsReplacesTheExpectedCallers() {
        h.start(tunnelPlugin(), packageName = TUNNEL_PACKAGE)

        // The list is applied before the entry names, so the first hook marks that it is in place.
        sendParams(
            RilCallerPlugin.TUNNEL_ID,
            RilCallerPlugin.KNOWN_APP_IDS_ITEM to "4242|bad|1001",
            RilCallerPlugin.TUNNEL_ITEM to tunnelNames,
        )
        val hooked = h.reporter.awaitReport { it is HookReport.Hooked && it.target.endsWith("#sendOemRilRequestRaw") }

        assertThat(hooked).isTrue()
        assertThat(RilKnownCallers.isKnown(4242)).isTrue()
        assertThat(RilKnownCallers.isKnown(RilKnownCallers.SYSTEM_APP_ID)).isFalse()
    }

    @Test
    fun oemRawRequestUsesTheOemHookChannel() {
        h.start(plugin())
        val m = method(FakePhoneService::class.java, "invokeOemRilRequestRaw")

        h.backend.invoke(m, service, arrayOf(ByteArray(4), ByteArray(8))) { args ->
            service.invokeOemRilRequestRaw(args[0] as ByteArray, args[1] as ByteArray)
        }

        assertThat(next()?.modem_client_seen?.channel).isEqualTo(ModemClientSeen.Channel.CHANNEL_OEM_HOOK)
    }

    @Test
    fun callFromThePhoneProcessItselfIsNotReported() {
        h.start(plugin())
        caller = Caller(uid = PHONE_UID, pid = 1)

        callSetNrMode()

        assertThat(none()).isNull()
        assertThat(nameLookups).isEmpty()
    }

    @Test
    fun ownUidIsNeverReportedEvenWhenTheProfileListLeavesItOut() {
        RilKnownCallers.replace(listOf(4242))
        h.start(plugin())
        caller = Caller(uid = PHONE_UID, pid = 1)

        callSetNrMode()

        assertThat(none()).isNull()
    }

    @Test
    fun expectedCallersInAnyUserAreNotReported() {
        h.start(plugin())

        caller = Caller(uid = RilKnownCallers.SYSTEM_APP_ID, pid = 2)
        callSetNrMode()
        // The phone app ID in user 10.
        caller = Caller(uid = 10 * RilKnownCallers.PER_USER_RANGE + RilKnownCallers.PHONE_APP_ID, pid = 3)
        callGetNrMode()

        assertThat(none()).isNull()
    }

    @Test
    fun profileListReplacesTheDefaults() {
        RilKnownCallers.replace(listOf(APP_UID))
        h.start(plugin())

        callSetNrMode()
        assertThat(none()).isNull()

        // The system server is no longer on the list.
        caller = Caller(uid = RilKnownCallers.SYSTEM_APP_ID, pid = 2)
        callGetNrMode()
        assertThat(next()?.modem_client_seen?.uid).isEqualTo(RilKnownCallers.SYSTEM_APP_ID)
    }

    @Test
    fun sameCallerAndRequestIsReportedOncePerWindow() {
        h.start(plugin())

        callSetNrMode()
        callSetNrMode()
        assertThat(next()).isNotNull()
        assertThat(none()).isNull()

        // A different request from the same caller is a new report.
        callGetNrMode()
        assertThat(next()).isNotNull()

        clock.advanceMinutes(2)
        callSetNrMode()
        assertThat(next()?.seq).isEqualTo(3L)
    }

    @Test
    fun differentCallersAreReportedSeparately() {
        h.start(plugin())

        callSetNrMode()
        caller = Caller(uid = APP_UID + 1, pid = APP_PID + 1)
        callSetNrMode()

        val uids = listOfNotNull(next(), next()).map { it.modem_client_seen?.uid }
        assertThat(uids).containsExactly(APP_UID, APP_UID + 1)
    }

    @Test
    fun requestArgumentsAndResultAreUnchanged() {
        h.start(plugin())

        val result = callSetNrMode(serial = 7, mode = 2)

        assertThat(result).isEqualTo(9)
        assertThat(next()).isNotNull()
    }

    @Test
    fun packageLookupFailureStillSendsTheEventWithoutAName() {
        nameFails = true
        h.start(plugin())

        callSetNrMode()

        val seen = next()?.modem_client_seen
        assertThat(seen?.uid).isEqualTo(APP_UID)
        assertThat(seen?.process_name).isEmpty()
    }

    @Test
    fun brokenCallerLookupLeavesTheRequestUntouched() {
        val broken = RilCallerPlugin(
            targets = listOf(proxyTarget),
            callerIds = { throw IllegalStateException("binder state") },
            ownUid = { PHONE_UID },
            packageNameOf = { "" },
            attach = {},
            send = { events += it },
            nanoClock = clock::read,
            elapsedNanos = { ELAPSED },
            wallMillis = { WALL },
        )
        h.start(broken)

        val result = callSetNrMode(serial = 1, mode = 1)

        assertThat(result).isEqualTo(2)
        assertThat(none()).isNull()
        assertThat(h.reporter.of<HookReport.Failed>().map { it.hookId }).contains(RilCallerPlugin.ID)
    }

    @Test
    fun noRequestPathInTheProcessIsReportedAsUnresolvedAndDoesNotAttach() {
        h.start(plugin(listOf(RilTarget("org.example.Missing", ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD))))

        assertThat(h.backend.installed).isEmpty()
        assertThat(attached).isEmpty()
        assertThat(h.reporter.of<HookReport.Unresolved>())
            .containsExactly(HookReport.Unresolved(RilCallerPlugin.ID, RilCallerPlugin.TARGET_LABEL, "no vendor request path in this process"))
    }

    @Test
    fun oneMissingPathDoesNotStopTheOthers() {
        h.start(plugin(listOf(RilTarget("org.example.Missing", ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD), oemTarget)))

        assertThat(h.backend.installed.map { it.first.name }).containsExactly("invokeOemRilRequestRaw")
        assertThat(h.reporter.of<HookReport.Unresolved>()).isEmpty()
    }

    @Test
    fun pluginRunsInThePhoneProcessOnly() {
        val plugin = plugin()
        h.start(plugin, packageName = "android")

        assertThat(h.backend.installed).isEmpty()
        assertThat(plugin.scope.packages).containsExactly("com.android.phone")
    }

    @Test
    fun knownCallerListIgnoresInvalidValuesAndIsCapped() {
        RilKnownCallers.replace(listOf(-1, RilKnownCallers.PER_USER_RANGE, 5000, 5000) + (20_000 until 21_000))

        assertThat(RilKnownCallers.isKnown(5000)).isTrue()
        assertThat(RilKnownCallers.isKnown(20_000)).isTrue()
        // Only the first 256 distinct valid values are kept: 5000 and 20000..20254.
        assertThat(RilKnownCallers.isKnown(20_254)).isTrue()
        assertThat(RilKnownCallers.isKnown(20_255)).isFalse()
        assertThat(RilKnownCallers.isKnown(-1)).isFalse()
        assertThat(RilKnownCallers.isKnown(RilKnownCallers.SYSTEM_APP_ID)).isFalse()
    }

    @Test
    fun auditForgetsTheOldestCallerWhenFull() {
        val audit = RilCallerAudit(PHONE_UID, clock::read, { 0L }, { 0L }, capacity = 2)
        val channel = ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD

        assertThat(audit.shouldReport(Caller(20_001, 1), channel, "r")).isTrue()
        assertThat(audit.shouldReport(Caller(20_002, 1), channel, "r")).isTrue()
        assertThat(audit.shouldReport(Caller(20_001, 1), channel, "r")).isFalse()
        assertThat(audit.shouldReport(Caller(20_003, 1), channel, "r")).isTrue()
        // 20002 was the least recently used entry, so it was forgotten.
        assertThat(audit.shouldReport(Caller(20_002, 1), channel, "r")).isTrue()
        assertThat(audit.suppressed).isEqualTo(1L)
    }

    @Test
    fun auditTruncatesALongPackageName() {
        val audit = RilCallerAudit(PHONE_UID, clock::read, { -5L }, { 0L })

        val event = audit.event(Caller(20_001, 1), ModemClientSeen.Channel.CHANNEL_OEM_HOOK, "a".repeat(500))

        assertThat(event.modem_client_seen?.process_name).hasLength(RilCallerAudit.MAX_PROCESS_NAME)
        assertThat(event.ts_elapsed_ns).isEqualTo(0L)
    }

    private companion object {
        const val PHONE_UID = 1001
        const val APP_UID = 10_123
        const val APP_PID = 4321
        const val ELAPSED = 5_000_000_000L
        const val WALL = 1_700_000_000_000L
        const val TUNNEL_PACKAGE = "com.qualcomm.qcrilmsgtunnel"
    }
}
