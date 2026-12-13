package dev.nightjar.mast.enforcement.actions.root_toggle

import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.nettype.FakeMaskPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.Masks
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootToggleActionTest {

    /** A phone with settings in memory. A missing setting cannot be read. */
    private class FakePort : RootTogglePort {
        val values: HashMap<Pair<RootToggle, Int?>, Boolean> = HashMap()
        val writes: MutableList<Triple<RootToggle, Int?, Boolean>> = mutableListOf()
        var refuse: Boolean = false

        /** True while the phone process restarts. */
        var notReady: Boolean = false

        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = if (notReady) null else values[toggle to slot]

        override suspend fun phoneNotReady(toggle: RootToggle, slot: Int?): Boolean = notReady

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
            if (refuse) return ToggleWrite.NotWritten("test refusal")
            writes += Triple(toggle, slot, enabled)
            values[toggle to slot] = enabled
            return ToggleWrite.Done
        }
    }

    private class MemoryStore : ToggleMemoryStore {
        var memory: ToggleMemory = ToggleMemory()
        var failSaves: Boolean = false
        var unreadable: Boolean = false

        override suspend fun load(): ToggleMemory? = if (unreadable) null else memory

        override suspend fun save(memory: ToggleMemory): Boolean {
            if (failSaves) return false
            this.memory = memory
            return true
        }
    }

    private val port = FakePort()
    private val store = MemoryStore()
    private val volteStore = MemoryStore()

    private val encryption = RootToggleAction(
        featureId = RootToggleFeatures.REQUIRE_ENCRYPTION_ID,
        configs = RootToggleFeatures.REQUIRE_ENCRYPTION,
        port = port,
        memory = store,
        capabilities = setOf(RootToggleFeatures.CIPHER_REQUIRE),
        signallingCost = false,
    )

    private val volte = RootToggleAction(
        featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
        configs = RootToggleFeatures.VOLTE_VOWIFI,
        port = port,
        memory = volteStore,
        capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
        signallingCost = true,
    )

    private val cipher = RootToggle.NULL_CIPHER_AND_INTEGRITY to null
    private val wifi0 = RootToggle.IMS_WIFI_CALLING to 0
    private val volte0 = RootToggle.IMS_VOLTE to 0

    private fun target(action: RootToggleAction, sim: SimSlot = SimSlot(0)) = Target(action.featureId, sim)

    private suspend fun planFor(action: RootToggleAction, featureValue: String, sim: SimSlot = SimSlot(0)): Plan {
        val value = checkNotNull(action.encode(featureValue))
        val outcome = action.plan(DesiredState(target(action, sim), value, "test"), action.observe(target(action, sim)))
        return (outcome as PlanOutcome.Change).plan
    }

    private fun recordOf(action: RootToggleAction, plan: Plan, sim: SimSlot = SimSlot(0)) = JournalRecord(
        txnId = TxnId(7L),
        featureId = action.featureId,
        actionId = action.meta.id,
        mechanism = RootToggleAction.MECHANISM,
        target = action.featureId,
        sim = sim,
        prevValue = plan.previousValue,
        newValue = plan.newValue,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "test",
        begunMs = 1L,
    )

    @Test
    fun `the encodings back on, off and the Wi-Fi calling mode only`() {
        assertThat(RootToggleAction.encode(RootToggleFeatures.REQUIRE_ENCRYPTION, "on")).isEqualTo("01")
        assertThat(RootToggleAction.encode(RootToggleFeatures.REQUIRE_ENCRYPTION, "off")).isEqualTo("00")
        assertThat(RootToggleAction.encode(RootToggleFeatures.VOLTE_VOWIFI, "mode:vowifi_off_volte_if_fallback")).isEqualTo("02")
        assertThat(RootToggleAction.encode(RootToggleFeatures.VOLTE_VOWIFI, "mode:vowifi_known_only")).isEqualTo("03")
        assertThat(encryption.meta.requires).containsExactly(RootToggleFeatures.CIPHER_REQUIRE)
    }

    @Test
    fun `a phone that is not ready refuses the change in preflight and nothing is written`() = runTest {
        port.values[cipher] = true
        port.notReady = true

        // The old preflight gave Ready, and the apply then failed on the phone.
        assertThat(encryption.preflight(planFor(encryption, "on"))).isEqualTo(PhoneReadiness.refusal())
        assertThat(port.writes).isEmpty()

        port.notReady = false
        assertThat(encryption.preflight(planFor(encryption, "on"))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `require encryption records the setting, refuses null ciphering and off puts it back`() = runTest {
        port.values[cipher] = true

        assertThat(encryption.preflight(planFor(encryption, "on"))).isEqualTo(PreflightResult.Ready)
        val on = encryption.apply(planFor(encryption, "on"), TxnId(1L))

        assertThat(on).isEqualTo(ApplyResult.Applied("01"))
        assertThat(port.values[cipher]).isFalse()
        assertThat(store.memory.entry("require_encryption@d").held).containsExactly(cipher.first.code, true)
        // A device-wide setting reads the same on every SIM target.
        assertThat(encryption.observe(target(encryption, SimSlot(1))).value).isEqualTo("01")

        val off = encryption.apply(planFor(encryption, "off"), TxnId(2L))

        assertThat(off).isEqualTo(ApplyResult.Applied("00"))
        assertThat(port.values[cipher]).isTrue()
        assertThat(store.memory.entries).isEmpty()
    }

    @Test
    fun `off while values are still held plans a clean-up that the runtime accepts and clears the memory`() = runTest {
        port.values[cipher] = true
        encryption.apply(planFor(encryption, "on"), TxnId(1L))
        // Someone else put the setting back: the value reads off, but the memory still holds it.
        port.values[cipher] = true
        val actual = encryption.observe(target(encryption))
        assertThat(actual.value).isEqualTo("00")
        assertThat(store.memory.entries).isNotEmpty()

        val plan = planFor(encryption, "off")

        assertThat(plan.previousAbsent).isTrue()
        assertThat(plan.previousValue).isNull()
        assertThat(EnforcementRuntime.expectsBefore(plan, actual)).isTrue()
        assertThat(encryption.apply(plan, TxnId(2L))).isEqualTo(ApplyResult.Applied("00"))
        assertThat(store.memory.entries).isEmpty()
        assertThat(port.values[cipher]).isTrue()
    }

    @Test
    fun `a setting that the user had set already stays as it was after off`() = runTest {
        port.values[cipher] = false

        encryption.apply(planFor(encryption, "on"), TxnId(1L))
        encryption.apply(planFor(encryption, "off"), TxnId(2L))

        assertThat(port.writes).isEmpty()
        assertThat(port.values[cipher]).isFalse()
    }

    @Test
    fun `a change by someone else shows as off so the block applies again`() = runTest {
        port.values[cipher] = true
        encryption.apply(planFor(encryption, "on"), TxnId(1L))

        port.values[cipher] = true

        assertThat(encryption.observe(target(encryption)).value).isEqualTo("00")
    }

    @Test
    fun `turning on and turning off both run at once`() = runTest {
        port.values[cipher] = true

        assertThat(encryption.apply(planFor(encryption, "on"), TxnId(1L))).isEqualTo(ApplyResult.Applied("01"))

        encryption.apply(planFor(encryption, "off"), TxnId(2L))
        assertThat(port.values[cipher]).isTrue()
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `the revert of a block restores the setting`() = runTest {
        port.values[cipher] = true
        val plan = planFor(encryption, "on")
        encryption.apply(plan, TxnId(1L))

        val reverted = encryption.revert(recordOf(encryption, plan))

        assertThat(reverted).isEqualTo(RevertResult.Reverted("00"))
        assertThat(port.values[cipher]).isTrue()
    }

    @Test
    fun `a revert after the user put the setting back changes nothing`() = runTest {
        port.values[cipher] = true
        val plan = planFor(encryption, "on")
        encryption.apply(plan, TxnId(1L))
        // The user turns the setting back by hand: the setting has two values, so it is the earlier one.
        port.values[cipher] = true

        val result = encryption.revert(recordOf(encryption, plan))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(port.writes).hasSize(1)
    }

    @Test
    fun `VoLTE and Wi-Fi calling are per SIM and the mode turns only Wi-Fi calling off`() = runTest {
        port.values[wifi0] = true
        port.values[volte0] = true

        assertThat(volte.observe(target(volte, SimSlot.DEVICE)).known).isFalse()
        assertThat(volte.apply(planFor(volte, "on"), TxnId(1L))).isEqualTo(ApplyResult.Applied("01"))
        assertThat(port.values[wifi0]).isFalse()
        assertThat(port.values[volte0]).isFalse()

        // From both off to the mode: VoLTE goes back to the user's value.
        assertThat(volte.apply(planFor(volte, "mode:vowifi_off_volte_if_fallback"), TxnId(2L)))
            .isEqualTo(ApplyResult.Applied("02"))
        assertThat(port.values[wifi0]).isFalse()
        assertThat(port.values[volte0]).isTrue()
        assertThat(volteStore.memory.entry("volte_vowifi_kill@0").held).containsExactly(RootToggle.IMS_WIFI_CALLING.code, true)
    }

    /** The VoLTE and Wi-Fi calling action with a 2G state per slot (null: cannot be read). */
    private fun volteWithTwoG(blocked: Map<Int, Boolean?>) = RootToggleAction(
        featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
        configs = RootToggleFeatures.VOLTE_VOWIFI,
        port = port,
        memory = volteStore,
        capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
        signallingCost = true,
        twoG = TwoGBlocked { slot -> blocked[slot] },
    )

    @Test
    fun `VoLTE stays on while 2G is blocked on the SIM and the refusal says why`() = runTest {
        port.values[wifi0] = true
        port.values[volte0] = true
        val action = volteWithTwoG(mapOf(0 to true))

        val result = action.preflight(planFor(action, "on"))

        assertThat(result).isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, RootToggleAction.VOLTE_KEPT_FOR_VOICE))
        assertThat(port.writes).isEmpty()
    }

    @Test
    fun `VoLTE off is refused on the SIM with 2G blocked and applies on the other SIM`() = runTest {
        val volte1 = RootToggle.IMS_VOLTE to 1
        val wifi1 = RootToggle.IMS_WIFI_CALLING to 1
        port.values[wifi0] = true
        port.values[volte0] = true
        port.values[wifi1] = true
        port.values[volte1] = true
        // 2G blocked on SIM 1 (index 0) only, read from the real sources.
        val net = NetRig(port = FakeMaskPort(0 to Masks.NO_2G, 1 to Masks.BASELINE))
        val reason = FakeReason(0 to MaskReading.Mask(Masks.BASELINE), 1 to MaskReading.Mask(Masks.BASELINE))
        val action = RootToggleAction(
            featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
            configs = RootToggleFeatures.VOLTE_VOWIFI,
            port = port,
            memory = volteStore,
            capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
            signallingCost = true,
            twoG = TwoGBlocked.of(net.controller, reason),
        )

        val first = planFor(action, "on", SimSlot(0))
        assertThat(action.preflight(first))
            .isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, RootToggleAction.VOLTE_KEPT_FOR_VOICE))
        assertThat(port.writes).isEmpty()

        val second = planFor(action, "on", SimSlot(1))
        assertThat(action.preflight(second)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(second, TxnId(3L))).isInstanceOf(ApplyResult.Applied::class.java)
        assertThat(port.values[volte1]).isFalse()
        assertThat(port.values[wifi1]).isFalse()
        // SIM 1 is untouched.
        assertThat(port.values[volte0]).isTrue()
        assertThat(port.values[wifi0]).isTrue()
    }

    @Test
    fun `the 2G state joins the enable 2G reason and the controller mask`() = runTest {
        val allowed = MaskReading.Mask(Masks.BASELINE)
        val noTwoG = MaskReading.Mask(Masks.NO_2G)
        val open = NetRig(port = FakeMaskPort(0 to Masks.BASELINE))
        val closed = NetRig(port = FakeMaskPort(0 to Masks.NO_2G))

        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to allowed)).blocked(0)).isFalse()
        // Either source blocks 2G.
        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to noTwoG)).blocked(0)).isTrue()
        assertThat(TwoGBlocked.of(closed.controller, FakeReason(0 to allowed)).blocked(0)).isTrue()
        // A phone without the reason uses the controller only.
        val missing = MaskReading.Unavailable(RootBinderReasons.API_MISSING)
        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to missing)).blocked(0)).isFalse()
        assertThat(TwoGBlocked.of(closed.controller, FakeReason(0 to missing)).blocked(0)).isTrue()
        // A reason that cannot be read now, with an allowing mask, is unknown.
        val unreadable = MaskReading.Unavailable("binder_dead")
        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to unreadable)).blocked(0)).isNull()
        // A failing read is unknown, not a crash.
        assertThat(TwoGBlocked.of(open.controller, FakeReason(throwOnRead = true)).blocked(0)).isNull()
        open.port.readFails = true
        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to allowed)).blocked(0)).isNull()
        assertThat(TwoGBlocked.of(open.controller, FakeReason(0 to noTwoG)).blocked(0)).isTrue()
    }

    /** An "enable 2G" reason with fixed readings per slot. */
    private class FakeReason(vararg readings: Pair<Int, MaskReading>, val throwOnRead: Boolean = false) :
        Enable2gReasonPort {
        private val readings = readings.toMap()

        override suspend fun read(slot: Int): MaskReading {
            if (throwOnRead) throw IllegalStateException("synthetic read failure")
            return readings[slot] ?: MaskReading.Unavailable("no reading")
        }

        override suspend fun write(slot: Int, mask: Long): MaskWriting = MaskWriting.NotWritten("read only")
    }

    @Test
    fun `VoLTE goes off when 2G is allowed, unknown or VoLTE is off already`() = runTest {
        port.values[wifi0] = true
        port.values[volte0] = true
        assertThat(volteWithTwoG(mapOf(0 to false)).preflight(planFor(volte, "on"))).isEqualTo(PreflightResult.Ready)
        // A 2G state that cannot be read does not stop the change.
        assertThat(volteWithTwoG(mapOf(0 to null)).preflight(planFor(volte, "on"))).isEqualTo(PreflightResult.Ready)
        // The Wi-Fi calling mode leaves VoLTE as it is, so 2G does not matter.
        val blocked = volteWithTwoG(mapOf(0 to true))
        assertThat(blocked.preflight(planFor(blocked, "mode:vowifi_off_volte_if_fallback"))).isEqualTo(PreflightResult.Ready)
        // VoLTE already off: turning it off cuts no voice path.
        port.values[volte0] = false
        assertThat(blocked.preflight(planFor(blocked, "on"))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `a setting that cannot be read still changes and says the old value was not saved`() = runTest {
        port.values[wifi0] = true
        // VoLTE of SIM 0 cannot be read.
        val plan = planFor(volte, "mode:vowifi_off_volte_if_fallback").copy(newValue = "01")

        assertThat(volte.preflight(plan)).isEqualTo(PreflightResult.Ready)
        val result = volte.apply(plan.copy(previousUnknown = true, previousValue = null, previousAbsent = false), TxnId(1L))

        assertThat(port.writes).isNotEmpty()
        assertThat(result).isInstanceOf(ApplyResult.Applied::class.java)
        assertThat((result as ApplyResult.Applied).oldValueNotSaved).isTrue()
    }

    @Test
    fun `a refused first write leaves the memory as it was`() = runTest {
        port.values[cipher] = true
        port.refuse = true

        val result = encryption.apply(planFor(encryption, "on"), TxnId(1L))

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(store.memory.entries).isEmpty()
    }

    @Test
    fun `a memory that cannot be stored still changes and says the old value was not saved`() = runTest {
        port.values[cipher] = true
        store.failSaves = true

        val result = encryption.apply(planFor(encryption, "on"), TxnId(1L))

        assertThat(result).isEqualTo(ApplyResult.Applied("01", oldValueNotSaved = true))
        assertThat(port.values[cipher]).isFalse()
    }

    @Test
    fun `a memory that cannot be read counts as empty and the change applies`() = runTest {
        port.values[cipher] = true
        val plan = planFor(encryption, "on")
        store.unreadable = true

        assertThat(encryption.preflight(plan)).isEqualTo(PreflightResult.Ready)
        assertThat(encryption.apply(plan, TxnId(1L))).isEqualTo(ApplyResult.Applied("01"))
        assertThat(port.values[cipher]).isFalse()
    }

    @Test
    fun `a revert with a memory that cannot be read has nothing to revert`() = runTest {
        port.values[cipher] = true
        val plan = planFor(encryption, "on")
        encryption.apply(plan, TxnId(1L))
        store.unreadable = true

        assertThat(encryption.revert(recordOf(encryption, plan))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `the memory text reads back and a broken line is refused`() {
        val memory = ToggleMemory(
            mapOf(
                "volte_vowifi_kill@0" to ToggleEntry(1, mapOf(5 to true, 6 to false)),
                "require_encryption@d" to ToggleEntry(1, mapOf(1 to true)),
            ),
        )

        assertThat(ToggleMemoryCodec.decode(ToggleMemoryCodec.encode(memory))).isEqualTo(memory)
        assertThat(ToggleMemoryCodec.decode("")).isEqualTo(ToggleMemory())
        assertThat(ToggleMemoryCodec.decode("key 1 5=2\n")).isNull()
        assertThat(ToggleMemoryCodec.decode("bad key 1\n")).isNull()
    }

    @Test
    fun `the preset modes reach the configuration with the same settings`() {
        val configs = RootToggleFeatures.VOLTE_VOWIFI

        assertThat(RootToggleAction.encode(configs, "mode:vowifi_off_volte_off")).isEqualTo("01")
        assertThat(RootToggleAction.encode(configs, "mode:vowifi_off")).isEqualTo("02")
        assertThat(RootToggleAction.encode(configs, "mode:vowifi_trusted_only")).isEqualTo("03")
        assertThat(RootToggleAction.encode(configs, "mode:vowifi_anywhere")).isNull()
        assertThat(RootToggleAction.encode(RootToggleFeatures.TRANSPARENCY, "on")).isEqualTo("01")
        assertThat(RootToggleAction.encode(RootToggleFeatures.N1_MODE, "on")).isEqualTo("01")
        assertThat(RootToggleAction.encode(RootToggleFeatures.N1_MODE, "off")).isEqualTo("00")
    }

    @Test
    fun `transparency turns on both indications device-wide and off puts back the old values`() = runTest {
        val transparency = RootToggleAction(
            featureId = RootToggleFeatures.TRANSPARENCY_ID,
            configs = RootToggleFeatures.TRANSPARENCY,
            port = port,
            memory = store,
            capabilities = setOf(RootToggleFeatures.TRANSPARENCY_ENABLE),
            signallingCost = false,
        )
        val disclosure = RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE to null
        val algorithms = RootToggle.SECURITY_ALGORITHMS_UPDATED to null
        port.values[disclosure] = false
        port.values[algorithms] = true

        val on = transparency.apply(planFor(transparency, "on"), TxnId(1L))

        assertThat(on).isEqualTo(ApplyResult.Applied("01"))
        assertThat(port.values[disclosure]).isTrue()
        assertThat(port.values[algorithms]).isTrue()
        assertThat(port.writes).containsExactly(Triple(disclosure.first, null, true))
        assertThat(store.memory.entry("transparency_events@d").held)
            .containsExactly(disclosure.first.code, false, algorithms.first.code, true)

        val off = transparency.apply(planFor(transparency, "off"), TxnId(2L))

        assertThat(off).isEqualTo(ApplyResult.Applied("00"))
        assertThat(port.values[disclosure]).isFalse()
        assertThat(port.values[algorithms]).isTrue()
    }

    @Test
    fun `Wi-Fi calling on known networks only follows the Wi-Fi network`() = runTest {
        var unknownWifi = true
        val known = RootToggleAction(
            featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
            configs = RootToggleFeatures.volteVowifi { unknownWifi },
            port = port,
            memory = volteStore,
            capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
            signallingCost = true,
        )
        port.values[wifi0] = true
        port.values[volte0] = true

        assertThat(known.apply(planFor(known, "mode:vowifi_trusted_only"), TxnId(1L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(port.values[wifi0]).isFalse()
        assertThat(port.values[volte0]).isTrue()

        // On a known network the user's own value comes back.
        unknownWifi = false
        assertThat(known.observe(target(known)).value).isEqualTo("00")
        assertThat(known.apply(planFor(known, "mode:vowifi_trusted_only"), TxnId(2L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(port.values[wifi0]).isTrue()

        // Off again on another network.
        unknownWifi = true
        assertThat(known.observe(target(known)).value).isEqualTo("00")
        assertThat(known.apply(planFor(known, "mode:vowifi_trusted_only"), TxnId(3L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(port.values[wifi0]).isFalse()

        assertThat(known.apply(planFor(known, "off"), TxnId(4L))).isEqualTo(ApplyResult.Applied("00"))
        assertThat(port.values[wifi0]).isTrue()
    }

    @Test
    fun `N1 mode is set per SIM and needs the concealment key observation`() = runTest {
        val n1 = RootToggleAction(
            featureId = RootToggleFeatures.N1_MODE_ID,
            configs = RootToggleFeatures.N1_MODE,
            port = port,
            memory = store,
            capabilities = setOf(RootToggleFeatures.N1_MODE_CONTROL, RootToggleFeatures.SUCI_PROFILE),
            signallingCost = true,
        )
        port.values[RootToggle.N1_MODE to 0] = false
        port.values[RootToggle.N1_MODE to 1] = false

        val on = n1.apply(planFor(n1, "on", SimSlot(1)), TxnId(1L))

        assertThat(on).isEqualTo(ApplyResult.Applied("01"))
        assertThat(port.values[RootToggle.N1_MODE to 1]).isTrue()
        assertThat(port.values[RootToggle.N1_MODE to 0]).isFalse()
        assertThat(n1.observe(target(n1, SimSlot(0))).value).isEqualTo("00")
        assertThat(n1.meta.requires).containsExactly(RootToggleFeatures.N1_MODE_CONTROL, RootToggleFeatures.SUCI_PROFILE)
    }

    /** A guard that logs each hold next to the phone writes, so the test sees their order. */
    private class RecordingGuard(private val events: MutableList<String>) : SettingGuardPort {
        val holds: MutableMap<String, Map<HeldSetting, Boolean>> = LinkedHashMap()

        override suspend fun hold(owner: String, values: Map<HeldSetting, Boolean>): GuardOutcome {
            holds[owner] = values
            events += "hold $owner ${values.entries.joinToString { "${it.key.toggle.name}/${it.key.slot}=${it.value}" }}"
            return GuardOutcome.HELD
        }
    }

    /** A port that logs each write into [events]. */
    private class LoggingPort(private val inner: FakePort, private val events: MutableList<String>) : RootTogglePort {
        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = inner.read(toggle, slot)

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
            events += "write ${toggle.name}/$slot=$enabled"
            return inner.write(toggle, slot, enabled)
        }
    }

    private fun guardedVolte(events: MutableList<String>, guard: RecordingGuard) = RootToggleAction(
        featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
        configs = RootToggleFeatures.VOLTE_VOWIFI,
        port = LoggingPort(port, events),
        memory = volteStore,
        capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
        signallingCost = true,
        guard = guard,
    )

    @Test
    fun `the guard holds the new values before the first write and releases them before a revert`() = runTest {
        val events = mutableListOf<String>()
        val guard = RecordingGuard(events)
        val action = guardedVolte(events, guard)
        port.values[wifi0] = true
        port.values[volte0] = true

        val plan = planFor(action, "mode:vowifi_off_volte_if_fallback")
        events.clear()
        assertThat(action.apply(plan, TxnId(1L))).isEqualTo(ApplyResult.Applied("02"))

        assertThat(events.first()).isEqualTo("hold volte_vowifi_kill@0 IMS_WIFI_CALLING/0=false")
        assertThat(events.indexOf("write IMS_WIFI_CALLING/0=false")).isGreaterThan(0)

        events.clear()
        assertThat(action.revert(recordOf(action, plan))).isEqualTo(RevertResult.Reverted("00"))

        assertThat(events.first()).isEqualTo("hold volte_vowifi_kill@0 ")
        assertThat(events).contains("write IMS_WIFI_CALLING/0=true")
        assertThat(guard.holds["volte_vowifi_kill@0"]).isEmpty()
    }

    @Test
    fun `observe puts the hold of a configuration in force back in place`() = runTest {
        val events = mutableListOf<String>()
        val guard = RecordingGuard(events)
        port.values[wifi0] = true
        port.values[volte0] = true
        guardedVolte(events, guard).apply(planFor(guardedVolte(events, guard), "on"), TxnId(1L))

        // A new action object stands for the app after a restart: its guard holds nothing yet.
        val restarted = RecordingGuard(mutableListOf())
        val action = guardedVolte(mutableListOf(), restarted)
        assertThat(action.observe(target(action)).value).isEqualTo("01")

        assertThat(restarted.holds["volte_vowifi_kill@0"]).containsExactly(
            HeldSetting(RootToggle.IMS_WIFI_CALLING, 0), false,
            HeldSetting(RootToggle.IMS_VOLTE, 0), false,
        )
        // A target with nothing in force holds nothing.
        action.observe(target(action, SimSlot(1)))
        assertThat(restarted.holds["volte_vowifi_kill@1"]).isEmpty()
    }

    @Test
    fun `a first write that the phone refuses puts the earlier hold back`() = runTest {
        val events = mutableListOf<String>()
        val guard = RecordingGuard(events)
        val action = guardedVolte(events, guard)
        port.values[wifi0] = true
        port.values[volte0] = true
        port.refuse = true

        val result = action.apply(planFor(action, "mode:vowifi_off_volte_if_fallback"), TxnId(1L))

        assertThat(result).isInstanceOf(ApplyResult.Failed::class.java)
        assertThat(guard.holds["volte_vowifi_kill@0"]).isEmpty()
    }

    @Test
    fun `a guard that fails never stops the change`() = runTest {
        val failing = object : SettingGuardPort {
            override suspend fun hold(owner: String, values: Map<HeldSetting, Boolean>): GuardOutcome = GuardOutcome.FAILED
        }
        val action = RootToggleAction(
            featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
            configs = RootToggleFeatures.VOLTE_VOWIFI,
            port = port,
            memory = volteStore,
            capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
            signallingCost = true,
            guard = failing,
        )
        port.values[wifi0] = true
        port.values[volte0] = true

        assertThat(action.apply(planFor(action, "mode:vowifi_off_volte_if_fallback"), TxnId(1L))).isEqualTo(ApplyResult.Applied("02"))
        assertThat(port.values[wifi0]).isFalse()
    }

    /** The Wi-Fi calling mode "trusted Wi-Fi only" with a switch for the trusted network and a guard. */
    private inner class TrustedRig(heldBack: HeldBackQuery? = null) {
        var onTrusted = false
        val events = mutableListOf<String>()
        val guard = RecordingGuard(events)
        val action = RootToggleAction(
            featureId = RootToggleFeatures.VOLTE_VOWIFI_ID,
            configs = RootToggleFeatures.volteVowifi { !onTrusted },
            port = port,
            memory = volteStore,
            capabilities = setOf(RootToggleFeatures.IMS_VOLTE, RootToggleFeatures.IMS_VOWIFI),
            signallingCost = true,
            guard = guard,
            heldBack = heldBack,
        )
        val target: Target = Target(action.featureId, SimSlot(0))
    }

    @Test
    fun `a value that the trusted Wi-Fi condition changed is the action's own, a reset by the phone is not`() = runTest {
        val rig = TrustedRig()
        port.values[wifi0] = true
        port.values[volte0] = true
        assertThat(rig.action.apply(planFor(rig.action, "mode:vowifi_trusted_only"), TxnId(1L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(rig.action.ownConditionChanged(rig.target)).isFalse()

        // The phone joins a trusted network: the user's own value must come back. Nothing outside changed it.
        rig.onTrusted = true
        assertThat(rig.action.observe(rig.target).value).isEqualTo("00")
        assertThat(rig.action.ownConditionChanged(rig.target)).isTrue()
        assertThat(rig.action.apply(planFor(rig.action, "mode:vowifi_trusted_only"), TxnId(2L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(port.values[wifi0]).isTrue()
        assertThat(rig.action.ownConditionChanged(rig.target)).isFalse()

        // The phone leaves the trusted network: Wi-Fi calling must go off again. Still the action's own change.
        rig.onTrusted = false
        assertThat(rig.action.observe(rig.target).value).isEqualTo("00")
        assertThat(rig.action.ownConditionChanged(rig.target)).isTrue()
        assertThat(rig.action.apply(planFor(rig.action, "mode:vowifi_trusted_only"), TxnId(3L))).isEqualTo(ApplyResult.Applied("03"))
        assertThat(port.values[wifi0]).isFalse()

        // The phone turns Wi-Fi calling back on while the condition stays: that is a reset by the phone.
        port.values[wifi0] = true
        assertThat(rig.action.observe(rig.target).value).isEqualTo("00")
        assertThat(rig.action.ownConditionChanged(rig.target)).isFalse()
        // A configuration without a condition never calls a difference its own.
        val plain = guardedVolte(mutableListOf(), RecordingGuard(mutableListOf()))
        assertThat(plain.ownConditionChanged(Target(plain.featureId, SimSlot(1)))).isFalse()
    }

    @Test
    fun `a revert while on a trusted network clears the memory and the phone hold and puts the user's value back`() = runTest {
        val rig = TrustedRig()
        port.values[wifi0] = true
        port.values[volte0] = true
        val plan = planFor(rig.action, "mode:vowifi_trusted_only")
        rig.action.apply(plan, TxnId(1L))
        // On a trusted network the value reads as off before any pass put the user's value back.
        rig.onTrusted = true
        assertThat(rig.action.observe(rig.target).value).isEqualTo("00")

        val result = rig.action.revert(recordOf(rig.action, plan))

        assertThat(result).isEqualTo(RevertResult.Reverted("00"))
        assertThat(port.values[wifi0]).isTrue()
        assertThat(volteStore.memory.entries).isEmpty()
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).isEmpty()
        // Off the trusted network again, the reverted feature holds nothing and reads off.
        rig.onTrusted = false
        assertThat(rig.action.observe(rig.target).value).isEqualTo("00")
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).isEmpty()
    }

    @Test
    fun `off clears a configuration that holds no values, so the phone hold ends`() = runTest {
        val rig = TrustedRig()
        port.values[wifi0] = true
        port.values[volte0] = true
        // The memory names the trusted-only mode with no saved values, as after a time on a trusted network.
        volteStore.memory = ToggleMemory().with("volte_vowifi_kill@0", ToggleEntry(3, emptyMap()))
        val actual = rig.action.observe(rig.target)
        assertThat(actual.value).isEqualTo("00")
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).isNotEmpty()

        val plan = (rig.action.plan(DesiredState(rig.target, "00", "test"), actual) as PlanOutcome.Change).plan
        assertThat(rig.action.apply(plan, TxnId(1L))).isEqualTo(ApplyResult.Applied("00"))

        assertThat(volteStore.memory.entries).isEmpty()
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).isEmpty()
        assertThat(port.values[wifi0]).isTrue()
    }

    @Test
    fun `a feature that the reconciler holds back holds nothing in the phone process`() = runTest {
        var held = false
        val rig = TrustedRig(heldBack = HeldBackQuery { featureId, sim -> held && featureId == "volte_vowifi_kill" && sim == SimSlot(0) })
        port.values[wifi0] = true
        port.values[volte0] = true
        rig.action.apply(planFor(rig.action, "mode:vowifi_trusted_only"), TxnId(1L))
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).containsExactly(HeldSetting(RootToggle.IMS_WIFI_CALLING, 0), false)

        held = true
        rig.action.observe(rig.target)
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).isEmpty()

        // Resume ends the hold: the next read holds the value again.
        held = false
        rig.action.observe(rig.target)
        assertThat(rig.guard.holds["volte_vowifi_kill@0"]).containsExactly(HeldSetting(RootToggle.IMS_WIFI_CALLING, 0), false)
    }
}
