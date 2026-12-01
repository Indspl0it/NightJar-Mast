package dev.nightjar.mast.enforcement.mechanisms.nv

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.profile.DeviceProfileDetails
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.NvApplies
import dev.nightjar.mast.dal.api.profile.NvRevert
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.safety.ActiveDeviceProfile
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class NvFileMechanismTest {
    private val bridge = FakeBridgeNvStore()
    private var entries = listOf(entry(FLAG), entry(MISSING, revert = NvRevert.UNLINK_IF_ABSENT), entry(LEVEL, encoding = "u16_le", max = 2))
    private var profileId = "lab-phone"
    private val mechanism = NvFileMechanism(
        store = bridge,
        profile = ActiveDeviceProfile { profile() },
        readTimeout = 1.seconds,
        writeTimeout = 1.seconds,
    )
    private val target = Target("modem_flag", SimSlot.DEVICE)

    init {
        bridge.files[FLAG] = byteArrayOf(0)
        bridge.files[LEVEL] = byteArrayOf(0x10, 0x00)
    }

    // ---------------------------------------------------------------------------------------------
    // Observe and plan

    @Test
    fun `observe gives the bytes, absent for a missing file and unknown for a read error`() = runTest {
        assertThat(mechanism.observe(target, FLAG).value).isEqualTo("00")
        assertThat(mechanism.observe(target, MISSING).absent).isTrue()
        bridge.readError = true
        assertThat(mechanism.observe(target, FLAG).known).isFalse()
    }

    @Test
    fun `a store that throws gives an unknown value`() = runTest {
        bridge.throwOnRead = true
        assertThat(mechanism.observe(target, FLAG).known).isFalse()
    }

    @Test
    fun `a plan is risky and uses the mechanism name`() = runTest {
        val actual = mechanism.observe(target, FLAG)
        val outcome = mechanism.plan(DesiredState(target, "01", "test"), actual)
        val plan = (outcome as PlanOutcome.Change).plan
        assertThat(plan.risky).isTrue()
        assertThat(plan.mechanism).isEqualTo(NvFileMechanism.MECHANISM)
        assertThat(plan.previousValue).isEqualTo("00")
    }

    @Test
    fun `applies and the restart need come from the profile entry`() = runTest {
        entries = listOf(entry(FLAG, applies = NvApplies.LIVE), entry(LEVEL, encoding = "u16_le", max = 2, applies = NvApplies.UNKNOWN))
        assertThat(mechanism.applies(FLAG)).isEqualTo(NvApplies.LIVE)
        assertThat(mechanism.needsModemRestart(FLAG)).isFalse()
        assertThat(mechanism.needsModemRestart(LEVEL)).isTrue()
        assertThat(mechanism.needsModemRestart(MISSING)).isNull()
    }

    // ---------------------------------------------------------------------------------------------
    // Preflight

    @Test
    fun `preflight is ready for a valid change of an allowed file`() = runTest {
        assertThat(mechanism.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `preflight allows a file that the profile does not list, a generic profile and no profile`() = runTest {
        entries = emptyList()
        assertThat(mechanism.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
        profileId = "generic-qualcomm"
        assertThat(mechanism.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
        val none = NvFileMechanism(bridge, ActiveDeviceProfile { null }, 1.seconds, 1.seconds)
        assertThat(none.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `preflight refuses a new value that is not hexadecimal`() = runTest {
        assertRefused(mechanism.preflight(plan("00", "zz"), FLAG), RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun `preflight allows a new file whatever the entry says`() = runTest {
        entries = listOf(entry(MISSING, revert = NvRevert.RESTORE_PREV))
        assertThat(mechanism.preflight(plan(null, "01"), MISSING)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `preflight refuses a changed file but lets an unreadable file go ahead`() = runTest {
        bridge.files[FLAG] = byteArrayOf(1)
        assertRefused(mechanism.preflight(plan("00", "01"), FLAG), RefuseReason.PREV_MISMATCH)
        bridge.readError = true
        assertThat(mechanism.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `without a store or for another mechanism nothing is supported`() = runTest {
        val none = NvFileMechanism(null, ActiveDeviceProfile { profile() }, 1.seconds, 1.seconds)
        assertThat(none.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Unsupported)
        assertThat(none.apply(plan("00", "01"), FLAG, TXN)).isEqualTo(ApplyResult.Unsupported)
        assertThat(mechanism.preflight(plan("00", "01").copy(mechanism = "other"), FLAG)).isEqualTo(PreflightResult.Unsupported)
    }

    // ---------------------------------------------------------------------------------------------
    // Apply and verify

    @Test
    fun `apply writes through the guarded store with the previous value`() = runTest {
        val result = mechanism.apply(plan("00", "01"), FLAG, TXN)

        assertThat(result).isEqualTo(ApplyResult.Applied("01"))
        val sent = bridge.sent.single()
        assertThat(sent.path).isEqualTo(FLAG)
        assertThat(sent.bytes).isEqualTo(byteArrayOf(1))
        assertThat(sent.expectPrev).isEqualTo(ExpectPrev.Value(byteArrayOf(0)))
        assertThat(sent.txn).isEqualTo(TXN)
        assertThat(mechanism.verify(plan("00", "01"), FLAG)).isInstanceOf(VerifyResult.Verified::class.java)
    }

    @Test
    fun `apply to a missing file expects it to be absent`() = runTest {
        assertThat(mechanism.apply(plan(null, "01"), MISSING, TXN)).isEqualTo(ApplyResult.Applied("01"))
        assertThat(bridge.sent.single().expectPrev).isEqualTo(ExpectPrev.Absent)
    }

    @Test
    fun `apply to a file that cannot be planned sends no exact previous value`() = runTest {
        assertThat(mechanism.apply(plan(null, "01").copy(previousAbsent = false, previousUnknown = true), FLAG, TXN)).isEqualTo(ApplyResult.Applied("01"))
        assertThat(bridge.sent.single().expectPrev).isEqualTo(ExpectPrev.Any)
    }

    @Test
    fun `apply reads the file itself when the bridge gives no read-back`() = runTest {
        bridge.readBackMode = ReadBack.NONE
        assertThat(mechanism.apply(plan("00", "01"), FLAG, TXN)).isEqualTo(ApplyResult.Applied("01"))
    }

    @Test
    fun `a read-back that differs is uncertain`() = runTest {
        bridge.readBackMode = ReadBack.WRONG
        assertThat(mechanism.apply(plan("00", "01"), FLAG, TXN)).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `a refusal of the bridge passes through and nothing changes`() = runTest {
        bridge.files[FLAG] = byteArrayOf(1)
        val result = mechanism.apply(plan("00", "01"), FLAG, TXN)
        assertThat(result).isEqualTo(ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "prev"))
    }

    @Test
    fun `the app has no path ban of its own and passes the never-touch refusal of the bridge through`() = runTest {
        bridge.refuseWith = ControlResult.Refused(RefuseReason.NEVER_TOUCH, "refused_never_touch")

        assertThat(mechanism.preflight(plan("00", "01"), FLAG)).isEqualTo(PreflightResult.Ready)
        val applied = mechanism.apply(plan("00", "01"), FLAG, TXN)

        assertThat(applied).isEqualTo(ApplyResult.Refused(RefuseReason.NEVER_TOUCH, "refused_never_touch"))
        assertThat(bridge.sent.single().path).isEqualTo(FLAG)
        assertThat(bridge.files[FLAG]).isEqualTo(byteArrayOf(0))
    }

    @Test
    fun `a write without an answer is uncertain`() = runTest {
        bridge.hangOnWrite = true
        assertThat(mechanism.apply(plan("00", "01"), FLAG, TXN)).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `a 16-bit value is written little-endian`() = runTest {
        val value = NvEncoding.U16_LE.encodeNumber(0x0120)!!
        assertThat(value).isEqualTo("2001")
        assertThat(mechanism.apply(plan("1000", value), LEVEL, TXN)).isEqualTo(ApplyResult.Applied("2001"))
        assertThat(bridge.files[LEVEL]).isEqualTo(byteArrayOf(0x20, 0x01))
    }

    // ---------------------------------------------------------------------------------------------
    // Revert

    @Test
    fun `revert writes the previous bytes with the transaction value as expected value`() = runTest {
        mechanism.apply(plan("00", "01"), FLAG, TXN)
        bridge.sent.clear()

        val result = mechanism.revert(record(prev = "00", new = "01"), FLAG, REVERT_TXN)

        assertThat(result).isEqualTo(RevertResult.Reverted("00"))
        val sent = bridge.sent.single()
        assertThat(sent.bytes).isEqualTo(byteArrayOf(0))
        assertThat(sent.expectPrev).isEqualTo(ExpectPrev.Value(byteArrayOf(1)))
        assertThat(sent.txn).isEqualTo(REVERT_TXN)
    }

    @Test
    fun `revert of a new file removes it when the entry allows it`() = runTest {
        mechanism.apply(plan(null, "01"), MISSING, TXN)

        val result = mechanism.revert(record(prev = null, new = "01"), MISSING, REVERT_TXN)

        assertThat(result).isEqualTo(RevertResult.Reverted(null))
        assertThat(bridge.files).doesNotContainKey(MISSING)
        assertThat(bridge.sent.last().bytes).isNull()
    }

    @Test
    fun `revert of a new file removes it whatever the entry says`() = runTest {
        bridge.files[MISSING] = byteArrayOf(1)
        entries = listOf(entry(MISSING, revert = NvRevert.RESTORE_PREV))
        val result = mechanism.revert(record(prev = null, new = "01"), MISSING, REVERT_TXN)
        assertThat(result).isEqualTo(RevertResult.Reverted(null))
    }

    @Test
    fun `revert does nothing when the file has the previous value and refuses a third value`() = runTest {
        assertThat(mechanism.revert(record(prev = "00", new = "01"), FLAG, REVERT_TXN)).isInstanceOf(RevertResult.NothingToRevert::class.java)
        bridge.files[LEVEL] = byteArrayOf(0x30, 0)
        val third = mechanism.revert(record(prev = "1000", new = "2000"), LEVEL, REVERT_TXN)
        assertThat((third as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(bridge.sent).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // Encoding

    @Test
    fun `encodings accept only their own sizes and values`() {
        assertThat(NvEncoding.of("u8_bool")).isEqualTo(NvEncoding.U8_BOOL)
        assertThat(NvEncoding.of("nope")).isNull()
        assertThat(NvEncoding.U8_BOOL.accepts("01", 1)).isTrue()
        assertThat(NvEncoding.U8_BOOL.accepts("02", 1)).isFalse()
        assertThat(NvEncoding.U8.accepts("ff", 1)).isTrue()
        assertThat(NvEncoding.U32_LE.accepts("01000000", 2)).isFalse()
        assertThat(NvEncoding.BYTES.accepts("0102", 2)).isTrue()
        assertThat(NvEncoding.BYTES.accepts("", 2)).isFalse()
        assertThat(NvEncoding.BYTES.accepts("ABCD", 2)).isFalse()
        assertThat(NvEncoding.U8.encodeNumber(256)).isNull()
        assertThat(NvEncoding.U8.encodeNumber(-1)).isNull()
        assertThat(NvEncoding.U32_LE.encodeNumber(0x01020304)).isEqualTo("04030201")
        assertThat(NvEncoding.U32_LE.decodeNumber("04030201")).isEqualTo(0x01020304L)
        assertThat(NvEncoding.U64_LE.decodeNumber("ffffffffffffffff")).isNull()
        assertThat(NvEncoding.BYTES.encodeNumber(1)).isNull()
        assertThat(NvEncoding.encodeBool(true)).isEqualTo("01")
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    private fun assertRefused(result: PreflightResult, reason: RefuseReason) {
        assertThat(result).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat((result as PreflightResult.Refused).reason).isEqualTo(reason)
    }

    private fun plan(previous: String?, next: String) = Plan(
        target = target,
        previousValue = previous,
        previousAbsent = previous == null,
        newValue = next,
        mechanism = NvFileMechanism.MECHANISM,
        risky = true,
    )

    private fun record(prev: String?, new: String) = JournalRecord(
        txnId = TXN,
        featureId = target.featureId,
        actionId = target.featureId,
        mechanism = NvFileMechanism.MECHANISM,
        target = "device",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        prevAbsent = prev == null,
        newValue = new,
        state = JournalState.COMMITTED,
        trigger = "test",
        begunMs = 1L,
        committedMs = 2L,
    )

    private fun profile() = DeviceProfileDetails(
        profileId = profileId,
        chipsetBackend = "qualcomm",
        oemExtension = null,
        nvAllowList = entries,
        backupPartitions = listOf("modemst1"),
        gpsConfPaths = emptyList(),
        quirks = emptySet(),
        maskSets = emptySet(),
        noteKeys = emptyList(),
    )

    private enum class ReadBack { BYTES, NONE, WRONG }

    /** A guarded writer in memory: it checks the expected previous value and reads back. */
    private class FakeBridgeNvStore : NvStore {
        data class Sent(val path: String, val bytes: ByteArray?, val expectPrev: ExpectPrev, val txn: TxnId)

        val files = mutableMapOf<String, ByteArray>()
        val sent = mutableListOf<Sent>()
        var readError = false
        var throwOnRead = false
        var hangOnWrite = false
        var refuseWith: ControlResult.Refused? = null
        var readBackMode = ReadBack.BYTES

        override val meta = PluginMeta("fake_nv", 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override fun allowList(): List<NvAllowListEntry> = emptyList()

        override suspend fun read(path: String): NvReadResult {
            check(!throwOnRead) { "read failed" }
            if (readError) return NvReadResult.Error("io")
            return files[path]?.let { NvReadResult.Present(it.copyOf()) } ?: NvReadResult.Absent
        }

        override suspend fun stat(path: String): NvStat? = null

        override suspend fun list(dir: String): List<NvEntry> = emptyList()

        override suspend fun write(path: String, bytes: ByteArray, expectPrev: ExpectPrev, txn: TxnId): ControlResult =
            change(path, bytes, expectPrev, txn)

        override suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId): ControlResult =
            change(path, null, expectPrev, txn)

        private suspend fun change(path: String, bytes: ByteArray?, expectPrev: ExpectPrev, txn: TxnId): ControlResult {
            sent += Sent(path, bytes, expectPrev, txn)
            if (hangOnWrite) awaitCancellation()
            refuseWith?.let { return it }
            val current = files[path]
            val matches = when (expectPrev) {
                ExpectPrev.Absent -> current == null
                ExpectPrev.Any -> true
                is ExpectPrev.Value -> current != null && current.contentEquals(expectPrev.bytes)
                is ExpectPrev.Sha256 -> false
            }
            if (!matches) return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "prev")
            if (bytes == null) files.remove(path) else files[path] = bytes.copyOf()
            return when (readBackMode) {
                ReadBack.BYTES -> ControlResult.Done(bytes)
                ReadBack.NONE -> ControlResult.Done(null)
                ReadBack.WRONG -> ControlResult.Done(byteArrayOf(0x55))
            }
        }
    }

    private companion object {
        const val FLAG = "/nv/item_files/lab/flag"
        const val MISSING = "/nv/item_files/lab/new_flag"
        const val LEVEL = "/nv/item_files/lab/level"
        val TXN = TxnId(41L)
        val REVERT_TXN = TxnId(42L)

        @Suppress("LongParameterList")
        fun entry(
            path: String,
            encoding: String = "u8_bool",
            max: Int = 1,
            writable: Boolean = true,
            applies: NvApplies = NvApplies.ON_MODEM_RESTART,
            revert: NvRevert = NvRevert.RESTORE_PREV,
        ) = NvAllowEntry(path, encoding, max, writable, applies, revert)
    }
}
