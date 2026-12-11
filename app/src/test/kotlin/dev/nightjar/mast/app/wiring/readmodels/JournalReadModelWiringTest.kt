package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.policy.reconcile.diff.CallHold
import dev.nightjar.mast.policy.reconcile.diff.DriftKey
import dev.nightjar.mast.policy.reconcile.diff.RefusalCause
import dev.nightjar.mast.dal.api.model.SimInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class JournalReadModelWiringTest {
    @Test
    fun `a key that stays keeps its time, a new key gets now and a gone key drops out`() {
        val first = stampFirstSeen(emptyMap<String, Long>(), listOf("a", "b"), 100L)
        val second = stampFirstSeen(first, listOf("b", "c"), 200L)

        assertThat(first).containsExactly("a", 100L, "b", 100L)
        assertThat(second).containsExactly("b", 100L, "c", 200L)
    }

    @Test
    fun `only a hook that is not linked reads as a wait for the hook`() {
        RefusalCause.entries.forEach { cause ->
            val expected = if (cause == RefusalCause.HOOK_NOT_LINKED) HeldReason.WAITING_FOR_HOOK else null
            assertThat(heldReasonOf(cause)).isEqualTo(expected)
        }
    }

    private class Inputs {
        val held = MutableStateFlow<Map<String, RefusalCause>>(emptyMap())
        val drift = MutableStateFlow<Set<DriftKey>>(emptySet())
        val callHeld = MutableStateFlow<Set<CallHold>>(emptySet())
        val calls = MutableStateFlow(CallActivity.IDLE)
        val modem = MutableStateFlow<Long?>(1_000L)
        val loads = AtomicLong()
        val now = AtomicLong(10_000L)

        fun source() = PolicyJournalContextSource(
            heldFeatures = held,
            driftHolds = drift,
            callHeld = callHeld,
            calls = calls,
            modemStartedMs = modem,
            restartRequired = {
                loads.incrementAndGet()
                setOf("apply_later")
            },
            clock = { now.get() },
        )
    }

    @Test
    fun `a hook wait carries the time it was first seen and the same time for every collector`() = runTest {
        val inputs = Inputs()
        val source = inputs.source()
        inputs.held.value = mapOf("require_encryption" to RefusalCause.HOOK_NOT_LINKED)

        val first = source.context().first()
        inputs.now.set(20_000L)
        inputs.held.value = mapOf(
            "require_encryption" to RefusalCause.HOOK_NOT_LINKED,
            "block_2g" to RefusalCause.HOOK_NOT_LINKED,
        )
        val second = source.context().first()

        assertThat(first.held.single().sinceMs).isEqualTo(10_000L)
        assertThat(first.held.single().reason).isEqualTo(HeldReason.WAITING_FOR_HOOK)
        val bySince = second.held.associate { it.featureId to it.sinceMs }
        assertThat(bySince).containsExactly("require_encryption", 10_000L, "block_2g", 20_000L)
    }

    @Test
    fun `a call hold is a held change for its SIM with a stable time and it wins over a hook wait`() = runTest {
        val inputs = Inputs()
        val source = inputs.source()
        inputs.held.value = mapOf("block_2g" to RefusalCause.HOOK_NOT_LINKED)
        inputs.callHeld.value = setOf(CallHold("block_2g", SimSlot(1)))

        val first = source.context().first()
        inputs.now.set(50_000L)
        val second = source.context().first()

        val call = first.held.last { it.reason == HeldReason.CALL_ACTIVE }
        assertThat(call.sim).isEqualTo(SimSlot(1))
        assertThat(call.sinceMs).isEqualTo(10_000L)
        assertThat(first.held.last().reason).isEqualTo(HeldReason.CALL_ACTIVE)
        assertThat(second.held.last { it.reason == HeldReason.CALL_ACTIVE }.sinceMs).isEqualTo(10_000L)
        inputs.callHeld.value = emptySet()
        assertThat(source.context().first().held.map { it.reason }).containsExactly(HeldReason.WAITING_FOR_HOOK)
    }

    @Test
    fun `a refusal that is not a hook wait is no held change`() = runTest {
        val inputs = Inputs()
        inputs.held.value = mapOf("a" to RefusalCause.APPLY_FAILED, "b" to RefusalCause.LOOP_GUARD)

        assertThat(inputs.source().context().first().held).isEmpty()
    }

    @Test
    fun `a wait that ends and starts again gets a new time`() = runTest {
        val inputs = Inputs()
        val source = inputs.source()
        inputs.held.value = mapOf("a" to RefusalCause.HOOK_NOT_LINKED)
        source.context().first()
        inputs.held.value = emptyMap()
        inputs.now.set(30_000L)
        source.context().first()
        inputs.held.value = mapOf("a" to RefusalCause.HOOK_NOT_LINKED)
        inputs.now.set(40_000L)

        assertThat(source.context().first().held.single().sinceMs).isEqualTo(40_000L)
    }

    @Test
    fun `a drift hold is a pause with a stable time`() = runTest {
        val inputs = Inputs()
        val source = inputs.source()
        inputs.drift.value = setOf(DriftKey("block_2g", SimSlot(1)))

        val first = source.context().first()
        inputs.now.set(99_000L)
        val second = source.context().first()

        assertThat(first.paused.single().sim).isEqualTo(SimSlot(1))
        assertThat(first.paused.single().sinceMs).isEqualTo(10_000L)
        assertThat(second.paused.single().sinceMs).isEqualTo(10_000L)
    }

    @Test
    fun `a call, the modem start and the restart list reach the context`() = runTest {
        val inputs = Inputs()
        inputs.calls.value = CallActivity.EMERGENCY_CALL

        val ctx = inputs.source().context().first()

        assertThat(ctx.callActive).isTrue()
        assertThat(ctx.modemStartedMs).isEqualTo(1_000L)
        assertThat(ctx.restartRequired).containsExactly("apply_later")
        inputs.calls.value = CallActivity.IDLE
        assertThat(inputs.source().context().first().callActive).isFalse()
    }

    private class Masks(var reading: MaskReading) : AllowedNetworkTypesPort {
        override suspend fun readUserMask(slot: Int): MaskReading = reading
        override suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting = MaskWriting.NotWritten("test")
    }

    private class Toggles(val values: MutableMap<Pair<RootToggle, Int?>, Boolean?> = mutableMapOf()) : RootTogglePort {
        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = values[toggle to slot]
        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite =
            ToggleWrite.NotWritten("test")
    }

    private fun readback(masks: Masks, toggles: Toggles, slots: List<SimSlot>) =
        PhoneRadioReadback(masks, toggles, { slots }, restarts = emptyFlow(), simChanges = emptyFlow(), resumes = emptyFlow())

    @Test
    fun `two folds that run at once give the same first-seen time`() {
        // Thread A reads the empty map, then its clock call waits until thread B has stored its
        // stamp. A's compare-and-set then fails, A folds again over B's map and must keep B's time.
        // A plain read-then-write would return 100 to A and 200 to B, and A would overwrite B.
        val ref = AtomicReference<Map<String, Long>>(emptyMap())
        val aRead = CountDownLatch(1)
        val bStored = CountDownLatch(1)
        val aCalls = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit<Map<String, Long>> {
                stampFirstSeenAtomically(ref, listOf("hook"), clock = {
                    if (aCalls.getAndIncrement() == 0) {
                        aRead.countDown()
                        check(bStored.await(5, TimeUnit.SECONDS)) { "Thread B did not store its stamp." }
                    }
                    100L
                })
            }
            check(aRead.await(5, TimeUnit.SECONDS)) { "Thread A did not start its fold." }
            val b = pool.submit<Map<String, Long>> {
                stampFirstSeenAtomically(ref, listOf("hook"), clock = { 200L }).also { bStored.countDown() }
            }

            val fromB = b.get(5, TimeUnit.SECONDS)
            val fromA = a.get(5, TimeUnit.SECONDS)

            assertThat(fromB).containsExactly("hook", 200L)
            assertThat(fromA).isEqualTo(fromB)
            assertThat(ref.get()).isEqualTo(fromB)
            assertThat(aCalls.get()).isEqualTo(2)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a SIM change after the first value triggers one more read, the first value does not`() = runTest {
        val slots = MutableStateFlow(listOf(SimInfo(SimSlot(0), present = true, iccidHash = null, imsiHash = null, esim = false)))
        val events = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { simChangeEvents(slots).collect { events += it } }

        assertThat(events).isEmpty()
        slots.value = slots.value + SimInfo(SimSlot(1), present = true, iccidHash = null, imsiHash = null, esim = true)
        assertThat(events).hasSize(1)
        slots.value = listOf(slots.value.last())
        assertThat(events).hasSize(2)
        job.cancel()
    }

    @Test
    fun `a removed SIM loses its call holds at the SIM change and an unknown SIM list removes nothing`() = runTest {
        fun sim(index: Int, present: Boolean = true) =
            SimInfo(SimSlot(index), present = present, iccidHash = null, imsiHash = null, esim = false)
        val holds = MutableStateFlow(setOf(CallHold("block_2g", SimSlot(0)), CallHold("block_2g", SimSlot(1))))
        val slots = MutableStateFlow<List<SimInfo>>(emptyList())
        val retained = ArrayList<Set<SimSlot>>()
        val seen = ArrayList<Set<CallHold>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            presentCallHolds(holds, slots) { present ->
                retained += present
                holds.value = holds.value.filterTo(HashSet()) { it.sim in present }
            }.collect { seen += it }
        }

        // The SIM list is not known yet: every hold stays and nothing is cleared.
        assertThat(seen.last()).hasSize(2)
        assertThat(retained).isEmpty()

        slots.value = listOf(sim(0), sim(1))
        assertThat(seen.last()).hasSize(2)

        // SIM 1 is taken out: its hold ends in the policy and on the screen.
        slots.value = listOf(sim(0), sim(1, present = false))
        assertThat(retained.last()).containsExactly(SimSlot(0))
        assertThat(seen.last()).containsExactly(CallHold("block_2g", SimSlot(0)))
        assertThat(holds.value).containsExactly(CallHold("block_2g", SimSlot(0)))
        job.cancel()
    }

    @Test
    fun `the read-back changes carry the SIM change events`() = runTest {
        val sims = MutableSharedFlow<Unit>()
        val readback = PhoneRadioReadback(
            Masks(MaskReading.Mask(1L)), Toggles(), { listOf(SimSlot(0)) },
            restarts = emptyFlow(), simChanges = sims, resumes = emptyFlow(),
        )
        val events = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { readback.changes.collect { events += it } }

        sims.emit(Unit)

        assertThat(events).hasSize(1)
        job.cancel()
    }

    @Test
    fun `the phone read-back turns the mask and the toggles into the matrix fields`() = runTest {
        val masks = Masks(MaskReading.Mask(NetworkTypeBits.REFERENCE_BASELINE and NetworkTypeBits.TWO_G.inv()))
        val toggles = Toggles(
            mutableMapOf(
                (RootToggle.NULL_CIPHER_AND_INTEGRITY to null) to false,
                (RootToggle.IMS_WIFI_CALLING to 0) to true,
            ),
        )

        val read = readback(masks, toggles, listOf(SimSlot(0))).read(SimSlot(0))

        assertThat(read.generations).containsExactly(RadioGeneration.G5, RadioGeneration.G4, RadioGeneration.G3)
        assertThat(read.requireEncryption).isTrue()
        assertThat(read.wifiCalling).isEqualTo(WifiCallingMode.EVERY_NETWORK)
    }

    @Test
    fun `null cipher allowed means encryption is not required and Wi-Fi calling off reads as off`() = runTest {
        val toggles = Toggles(
            mutableMapOf(
                (RootToggle.NULL_CIPHER_AND_INTEGRITY to null) to true,
                (RootToggle.IMS_WIFI_CALLING to 1) to false,
            ),
        )

        val read = readback(Masks(MaskReading.Mask(NetworkTypeBits.LTE)), toggles, listOf(SimSlot(1))).read(SimSlot(1))

        assertThat(read.requireEncryption).isFalse()
        assertThat(read.wifiCalling).isEqualTo(WifiCallingMode.OFF)
    }

    @Test
    fun `an unreadable mask, an empty mask and unreadable toggles are unknown`() = runTest {
        val unreadable = readback(Masks(MaskReading.Unavailable("no service")), Toggles(), listOf(SimSlot(0))).read(SimSlot(0))
        val empty = readback(Masks(MaskReading.Mask(0L)), Toggles(), listOf(SimSlot(0))).read(SimSlot(0))

        listOf(unreadable, empty).forEach {
            assertThat(it.generations).isNull()
            assertThat(it.requireEncryption).isNull()
            assertThat(it.wifiCalling).isNull()
        }
    }

    @Test
    fun `the SIM list drops the device slot and falls back to SIM 0 when the phone reports none`() = runTest {
        val some = readback(Masks(MaskReading.Mask(1L)), Toggles(), listOf(SimSlot.DEVICE, SimSlot(1)))
        val none = readback(Masks(MaskReading.Mask(1L)), Toggles(), emptyList())

        assertThat(some.sims()).containsExactly(SimSlot(1))
        assertThat(none.sims()).containsExactly(SimSlot(0))
    }

    private class Reason(var reading: MaskReading) : Enable2gReasonPort {
        override suspend fun read(slot: Int): MaskReading = reading
        override suspend fun write(slot: Int, mask: Long): MaskWriting = MaskWriting.NotWritten("test")
    }

    private fun readbackWithReason(user: Long, reason: MaskReading) = PhoneRadioReadback(
        Masks(MaskReading.Mask(user)), Toggles(), { listOf(SimSlot(0)) },
        restarts = emptyFlow(), simChanges = emptyFlow(), resumes = emptyFlow(), enable2g = Reason(reason),
    )

    @Test
    fun `2G blocked by the enable 2G reason reads as blocked although the user mask allows it`() = runTest {
        // The lab phone after block 2G: the user mask holds every type, the reason mask has no 2G bit.
        val read = readbackWithReason(
            user = NetworkTypeBits.ALL_KNOWN,
            reason = MaskReading.Mask(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv()),
        ).read(SimSlot(0))

        assertThat(read.generations).containsExactly(RadioGeneration.G5, RadioGeneration.G4, RadioGeneration.G3)
        assertThat(read.unknownGenerations).isEmpty()
    }

    @Test
    fun `a phone without the enable 2G reason reads the user mask alone`() = runTest {
        val read = readbackWithReason(
            user = NetworkTypeBits.ALL_KNOWN,
            reason = MaskReading.Unavailable(RootBinderReasons.API_MISSING),
        ).read(SimSlot(0))

        assertThat(read.generations).contains(RadioGeneration.G2)
        assertThat(read.unknownGenerations).isEmpty()
    }

    @Test
    fun `an enable 2G reason that cannot be read leaves 2G unknown, never allowed`() = runTest {
        val read = readbackWithReason(
            user = NetworkTypeBits.ALL_KNOWN,
            reason = MaskReading.Unavailable("binder_dead"),
        ).read(SimSlot(0))

        assertThat(read.unknownGenerations).containsExactly(RadioGeneration.G2)
    }

    @Test
    fun `2G that the user mask blocks stays blocked when the reason cannot be read`() = runTest {
        val read = readbackWithReason(
            user = NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv(),
            reason = MaskReading.Unavailable("binder_dead"),
        ).read(SimSlot(0))

        assertThat(read.generations).doesNotContain(RadioGeneration.G2)
        assertThat(read.unknownGenerations).isEmpty()
    }
}
