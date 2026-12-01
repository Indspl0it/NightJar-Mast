package dev.nightjar.mast.hook.host

import dev.nightjar.mast.hook.ipc.IHookSink
import dev.nightjar.mast.hook.payload.health.HookHealthState
import dev.nightjar.mast.hook.payload.health.HookManifest
import dev.nightjar.mast.hook.payload.health.HookManifestEvents
import dev.nightjar.mast.hook.payload.health.ManifestEntry
import dev.nightjar.mast.hook.payload.health.ProcessIdentity
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HookHubTest {
    private val identity = FakePeerIdentity.standard()
    private val clock = FakeNanos()
    private val hub = HookHub(SinkCallerPolicy(identity), clock)
    private val received = ArrayList<Pair<Int, NormalizedEvent>>()

    init {
        hub.setEventListener { uid, event -> received += uid to event }
    }

    private fun registerPhone(
        control: FakeControl = FakeControl(),
        ids: Array<out String?>? = arrayOf("emergency_observe"),
    ): Int =
        hub.register(PHONE_UID, control, "com.android.phone", ids)

    private fun policy(version: Long, vararg ids: String) = PolicySnapshot(
        version = version,
        hooks = ids.map { PolicySnapshot.HookPolicy(hook_id = it, mode = PolicySnapshot.Mode.MODE_CONFIRM) },
    )

    @Test
    fun protocolConstantsMatchTheAidl() {
        assertEquals(IHookSink.PROTOCOL_VERSION, HostLimits.PROTOCOL_VERSION)
        assertEquals(IHookSink.REGISTER_REJECTED, HostLimits.REGISTER_REJECTED)
    }

    // ------------------------------------------------------------------ register

    @Test
    fun trustedProcessRegistersAndGetsTheCurrentState() {
        val control = FakeControl()
        assertEquals(HostLimits.PROTOCOL_VERSION, registerPhone(control, arrayOf("b_hook", "a_hook", "a_hook")))
        val info = hub.processes.value.single()
        assertEquals(PHONE_UID, info.uid)
        assertEquals("com.android.phone", info.peerPackage)
        assertEquals(listOf("a_hook", "b_hook"), info.hookIds)
        // No snapshot yet, so only the kill switches go out.
        assertEquals(listOf("kill:false:"), control.calls)
    }

    @Test
    fun rilTunnelRegistersWithoutManifest() {
        val first = hub.register(QTI_PHONE_UID, FakeControl(), "com.qti.phone", null)
        assertEquals(HostLimits.PROTOCOL_VERSION, first)
        assertEquals(emptyList(), hub.processes.value.single().hookIds)
        val again = hub.register(QTI_PHONE_UID, FakeControl(), "com.qti.phone", emptyArray())
        assertEquals(HostLimits.PROTOCOL_VERSION, again)
    }

    @Test
    fun untrustedCallerIsRejected() {
        val control = FakeControl()
        val answer = hub.register(OTHER_APP_UID, control, "com.example.other", arrayOf("x"))
        assertEquals(HostLimits.REGISTER_REJECTED, answer)
        assertTrue(hub.processes.value.isEmpty())
        assertTrue(control.calls.isEmpty())
    }

    @Test
    fun badRegisterArgumentsAreRejected() {
        assertEquals(HostLimits.REGISTER_REJECTED, hub.register(PHONE_UID, null, "com.android.phone", null))
        assertEquals(HostLimits.REGISTER_REJECTED, registerPhone(ids = arrayOf("Bad-Id")))
        assertEquals(HostLimits.REGISTER_REJECTED, registerPhone(ids = arrayOf(null)))
        assertEquals(HostLimits.REGISTER_REJECTED, registerPhone(ids = Array(257) { "h$it" }))
        assertEquals(HostLimits.REGISTER_REJECTED, hub.register(PHONE_UID, FakeControl(), null, null))
        assertEquals(HostLimits.REGISTER_REJECTED, hub.register(PHONE_UID, FakeControl(), "", null))
        assertEquals(HostLimits.REGISTER_REJECTED, hub.register(PHONE_UID, FakeControl(), "a b", null))
        assertEquals(HostLimits.REGISTER_REJECTED, hub.register(PHONE_UID, FakeControl(), "p".repeat(129), null))
        assertTrue(hub.processes.value.isEmpty())
    }

    @Test
    fun deadControlIsRejected() {
        assertEquals(HostLimits.REGISTER_REJECTED, registerPhone(FakeControl(alive = false)))
        assertTrue(hub.processes.value.isEmpty())
    }

    @Test
    fun registerReplaysPolicyAndKillSwitches() {
        assertEquals(PolicyPushResult.ACCEPTED, hub.pushPolicy(policy(3, "emergency_observe")))
        hub.setKillSwitches(false, listOf("esim_guard", "Bad", "emergency_observe"))
        val control = FakeControl()
        registerPhone(control)
        assertEquals(
            listOf("kill:false:emergency_observe,esim_guard", "policy"),
            control.calls,
        )
        assertEquals(3L, PolicySnapshot.ADAPTER.decode(control.snapshots.single()).version)
    }

    @Test
    fun newRegisterFromSameUidReplacesTheOldProcess() {
        val old = FakeControl()
        val new = FakeControl()
        registerPhone(old)
        registerPhone(new, arrayOf("other_hook"))
        assertEquals(listOf("other_hook"), hub.processes.value.single().hookIds)
        assertEquals(1, old.unlinked)
        // The old process dies later: the new one stays.
        old.die()
        assertEquals(1, hub.processes.value.size)
        assertTrue(hub.release(PHONE_UID, 7, true))
        assertEquals("release:7:true", new.calls.last())
    }

    @Test
    fun twoLiveProcessesOfOneUidEachGetTheirOwnSession() {
        val phone = FakeControl()
        val other = FakeControl()
        val first = hub.open(PHONE_UID, phone, "com.android.phone", arrayOf("emergency_observe"))
        val second = hub.open(PHONE_UID, other, "com.android.phone:other", arrayOf("other_hook"))

        assertTrue(first > 0 && second > 0 && first != second)
        assertEquals(setOf("com.android.phone", "com.android.phone:other"), hub.processes.value.map { it.processName }.toSet())
        assertEquals(setOf(first, second), hub.processes.value.map { it.sessionId }.toSet())
        // Neither session was refused or unlinked.
        assertEquals(0, phone.unlinked)
        assertEquals(0, other.unlinked)
    }

    @Test
    fun eventsAndAnswersAreKeyedBySessionAndNotByUid() {
        val phone = FakeControl()
        val other = FakeControl()
        val first = hub.open(PHONE_UID, phone, "com.android.phone", null)
        val second = hub.open(PHONE_UID, other, "com.android.phone:other", null)

        hub.onEvent(first, PHONE_UID, 1, hookEvent().bytes())
        hub.onEvent(second, PHONE_UID, 1, hookEvent().bytes())
        hub.onEvent(second, PHONE_UID, 2, hookEvent().bytes())

        val counts = hub.processes.value.associate { it.sessionId to it.eventsAccepted }
        assertEquals(mapOf(first to 1L, second to 2L), counts)
        // A session binder that another UID got hold of delivers nothing.
        hub.onEvent(first, OTHER_APP_UID, 2, hookEvent().bytes())
        assertEquals(1L, hub.processes.value.single { it.sessionId == first }.eventsAccepted)
    }

    @Test
    fun aCommandOrAnAnswerForAUidWithTwoSessionsNeedsTheSession() {
        val first = hub.open(PHONE_UID, FakeControl(), "com.android.phone", null)
        val second = hub.open(PHONE_UID, FakeControl(), "com.android.phone:other", null)

        // The uid variants refuse when they could hit the wrong process.
        assertFalse(hub.release(PHONE_UID, 7, true))
        assertTrue(hub.releaseSession(first, 7, true))
        assertTrue(hub.releaseSession(second, 8, false))
    }

    @Test
    fun theManifestEventSetsTheHookStatesWithoutAnyEventListener() {
        val session = hub.open(PHONE_UID, FakeControl(), "com.android.phone", null)
        val manifest = HookManifestEvents.toEvent(
            HookManifest(
                ProcessIdentity("com.android.phone", 36, "oplus"),
                listOf(
                    ManifestEntry("ims_gate", HookHealthState.ACTIVE, 0),
                    ManifestEntry("oplus_keylog", HookHealthState.KILLED, 2),
                ),
            ),
            elapsedNanos = 5_000L,
            wallMillis = 1L,
        )

        hub.onEvent(session, PHONE_UID, 1, manifest.bytes())

        val states = hub.processes.value.single().hookStates
        assertEquals(mapOf("ims_gate" to HookHealthState.ACTIVE, "oplus_keylog" to HookHealthState.KILLED), states)
        // A later manifest replaces the list.
        val next = HookManifestEvents.toEvent(
            HookManifest(ProcessIdentity("com.android.phone", 36, "oplus"), listOf(ManifestEntry("ims_gate", HookHealthState.DISABLED, 3))),
            elapsedNanos = 6_000L,
            wallMillis = 2L,
        )
        hub.onEvent(session, PHONE_UID, 2, next.bytes())
        assertEquals(mapOf("ims_gate" to HookHealthState.DISABLED), hub.processes.value.single().hookStates)
    }

    @Test
    fun aRestartOfTheSameProcessReplacesOnlyItsOwnSession() {
        val phone = FakeControl()
        val other = FakeControl()
        hub.open(PHONE_UID, phone, "com.android.phone", null)
        val otherId = hub.open(PHONE_UID, other, "com.android.phone:other", null)
        hub.open(PHONE_UID, FakeControl(), "com.android.phone", null)

        assertEquals(2, hub.processes.value.size)
        assertEquals(1, phone.unlinked)
        assertEquals(0, other.unlinked)
        assertTrue(hub.releaseSession(otherId, 1, true))
    }

    @Test
    fun processDeathRemovesIt() {
        val control = FakeControl()
        registerPhone(control)
        control.die()
        assertTrue(hub.processes.value.isEmpty())
        assertFalse(hub.release(PHONE_UID, 1, false))
    }

    // ------------------------------------------------------------------ events

    @Test
    fun eventFromRegisteredProcessReachesTheListener() {
        registerPhone()
        val event = hookEvent(sim = 1)
        hub.onEvent(PHONE_UID, 1, event.bytes())
        assertEquals(listOf(PHONE_UID to event), received)
        assertEquals(1L, hub.processes.value.single().eventsAccepted)
    }

    @Test
    fun eventFromUnregisteredOrUntrustedUidIsDropped() {
        hub.onEvent(PHONE_UID, 1, hookEvent().bytes())
        hub.onEvent(OTHER_APP_UID, 1, hookEvent().bytes())
        assertTrue(received.isEmpty())
    }

    @Test
    fun badEventsAreRefusedAndCounted() {
        registerPhone()
        hub.onEvent(PHONE_UID, 1, null)
        hub.onEvent(PHONE_UID, 2, ByteArray(0))
        hub.onEvent(PHONE_UID, 3, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        hub.onEvent(PHONE_UID, 4, hookEvent(source = Source.SOURCE_F3).bytes())
        hub.onEvent(PHONE_UID, 5, hookEvent(backend = "qualcomm").bytes())
        hub.onEvent(PHONE_UID, 6, ByteArray(HostLimits.MAX_EVENT_BYTES + 1))
        assertTrue(received.isEmpty())
        assertEquals(6L, hub.processes.value.single().eventsRefused)
    }

    @Test
    fun sequenceGapsAreCountedAndRepeatsIgnored() {
        registerPhone()
        hub.onEvent(PHONE_UID, 1, hookEvent().bytes())
        hub.onEvent(PHONE_UID, 4, hookEvent().bytes())
        hub.onEvent(PHONE_UID, 4, hookEvent().bytes())
        hub.onEvent(PHONE_UID, 2, hookEvent().bytes())
        val info = hub.processes.value.single()
        assertEquals(2L, info.sequenceGaps)
        assertEquals(2L, info.eventsAccepted)
        assertEquals(2, received.size)
    }

    @Test
    fun firstEventAfterRegisterStartsTheCount() {
        registerPhone()
        hub.onEvent(PHONE_UID, 10, hookEvent().bytes())
        assertEquals(0L, hub.processes.value.single().sequenceGaps)
    }

    @Test
    fun trustIsCheckedAgainAfterTheCacheTime() {
        registerPhone()
        identity.packages[PHONE_UID] = listOf("com.example.other")
        hub.onEvent(PHONE_UID, 1, hookEvent().bytes())
        assertEquals(1, received.size)
        clock.now += HostLimits.TRUST_CACHE_NANOS
        hub.onEvent(PHONE_UID, 2, hookEvent().bytes())
        assertEquals(1, received.size)
    }

    @Test
    fun listenerFaultDoesNotEscape() {
        hub.setEventListener { _, _ -> throw IllegalStateException("bus down") }
        registerPhone()
        hub.onEvent(PHONE_UID, 1, hookEvent().bytes())
        assertEquals(1L, hub.processes.value.single().eventsAccepted)
    }

    @Test
    fun droppedTotalOnlyGrows() {
        registerPhone()
        hub.onEventsDropped(PHONE_UID, 5)
        hub.onEventsDropped(PHONE_UID, 3)
        hub.onEventsDropped(PHONE_UID, -1)
        hub.onEventsDropped(OTHER_APP_UID, 50)
        assertEquals(5L, hub.processes.value.single().droppedByHook)
    }

    @Test
    fun manifestChangeReplacesTheList() {
        registerPhone()
        hub.onManifestChanged(PHONE_UID, arrayOf("z_hook", "a_hook"))
        assertEquals(listOf("a_hook", "z_hook"), hub.processes.value.single().hookIds)
        hub.onManifestChanged(PHONE_UID, arrayOf("BAD"))
        hub.onManifestChanged(PHONE_UID, null)
        hub.onManifestChanged(OTHER_APP_UID, arrayOf("x"))
        assertEquals(listOf("a_hook", "z_hook"), hub.processes.value.single().hookIds)
    }

    // ------------------------------------------------------------------ confirmations

    @Test
    fun confirmRequestReachesTheListenerAndReleaseGoesBack() {
        val requests = ArrayList<HookConfirmRequest>()
        hub.setConfirmListener { requests += it }
        val control = FakeControl()
        registerPhone(control)
        hub.onConfirmRequest(PHONE_UID, 9, 2, byteArrayOf(1, 2))
        val request = requests.single()
        assertEquals(9L, request.confirmId)
        assertEquals("com.android.phone", request.processName)
        assertContentEquals(byteArrayOf(1, 2), request.details)
        assertTrue(hub.release(request.uid, request.confirmId, false))
        assertEquals("release:9:false", control.calls.last())
    }

    @Test
    fun badConfirmRequestsAreDropped() {
        val requests = ArrayList<HookConfirmRequest>()
        hub.setConfirmListener { requests += it }
        registerPhone()
        hub.onConfirmRequest(PHONE_UID, 1, 1, null)
        hub.onConfirmRequest(PHONE_UID, 2, 1, ByteArray(HostLimits.MAX_CONFIRM_DETAILS_BYTES + 1))
        hub.onConfirmRequest(OTHER_APP_UID, 3, 1, byteArrayOf())
        assertTrue(requests.isEmpty())
    }

    // ------------------------------------------------------------------ policy and state pushes

    @Test
    fun policyGoesToEveryProcess() {
        val phone = FakeControl()
        val tunnel = FakeControl()
        registerPhone(phone)
        hub.register(QTI_PHONE_UID, tunnel, "com.qti.phone", null)
        assertEquals(PolicyPushResult.ACCEPTED, hub.pushPolicy(policy(1, "emergency_observe")))
        assertEquals("policy", phone.calls.last())
        assertEquals("policy", tunnel.calls.last())
        val sent = PolicySnapshot.ADAPTER.decode(phone.snapshots.single())
        assertEquals(PolicySnapshot.Mode.MODE_CONFIRM, sent.hooks.single().mode)
    }

    @Test
    fun stalePolicyIsRejected() {
        assertEquals(PolicyPushResult.ACCEPTED, hub.pushPolicy(policy(5)))
        assertEquals(PolicyPushResult.REJECTED_STALE, hub.pushPolicy(policy(5)))
        assertEquals(PolicyPushResult.REJECTED_STALE, hub.pushPolicy(policy(4)))
    }

    @Test
    fun invalidPolicyIsRejected() {
        assertEquals(PolicyPushResult.REJECTED_INVALID, hub.pushPolicy(policy(0)))
        assertEquals(PolicyPushResult.REJECTED_INVALID, hub.pushPolicy(policy(1, "a_hook", "a_hook")))
        assertEquals(PolicyPushResult.REJECTED_INVALID, hub.pushPolicy(policy(1, "Bad")))
        assertEquals(PolicyPushResult.REJECTED_INVALID, hub.pushPolicy(policy(1, *Array(257) { "h$it" })))
        // A rejected snapshot does not raise the version.
        assertEquals(PolicyPushResult.ACCEPTED, hub.pushPolicy(policy(1)))
    }

    @Test
    fun tooManyKillSwitchIdsTurnEveryHookOff() {
        val control = FakeControl()
        registerPhone(control)
        hub.setKillSwitches(false, List(300) { "h$it" })
        assertEquals("kill:true:", control.calls.last())
    }

    @Test
    fun hookSwitchedOffFollowsTheKillSwitches() {
        assertFalse(hub.isHookSwitchedOff("aosp_emergency_observe"))

        hub.setKillSwitches(false, listOf("aosp_emergency_observe"))
        assertTrue(hub.isHookSwitchedOff("aosp_emergency_observe"))
        assertFalse(hub.isHookSwitchedOff("emergency_observe"))

        hub.setKillSwitches(true, emptyList())
        assertTrue(hub.isHookSwitchedOff("emergency_observe"))

        hub.setKillSwitches(false, emptyList())
        assertFalse(hub.isHookSwitchedOff("aosp_emergency_observe"))
    }
}
