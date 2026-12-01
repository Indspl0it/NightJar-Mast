package dev.nightjar.mast.dal.api.fakes

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

// Uses only the public API of the fixtures, through a small fake where a helper is internal.
@OptIn(ExperimentalCoroutinesApi::class)
class FakeSupportTest {
    private val path = "/nv/item_files/test/a"
    private fun store() = FakeNvStore(
        allowList = listOf(
            NvAllowListEntry(path, writable = true, maxBytes = 8, appliesLive = true),
        ),
    )

    @Test
    fun callLogKeepsOrderAndCopiesByteArrays() = runTest {
        val store = store()
        val bytes = byteArrayOf(1, 2)
        store.write(path, bytes, ExpectPrev.Absent, TxnId(7))
        bytes[0] = 9
        store.read(path)

        val log = store.callLog
        assertThat(log.methods()).containsExactly("write", "read").inOrder()
        assertThat((log.calls[0].args[1] as ByteArray).toList()).containsExactly(1.toByte(), 2.toByte()).inOrder()
        assertThat(log.txns()).containsExactly(TxnId(7))
        assertThat(log.callsTo("read").single().args).containsExactly(path)
        log.clear()
        assertThat(log.calls).isEmpty()
    }

    @Test
    fun queuedFaultsApplyBeforePersistentFaultsAndRunOut() = runTest {
        val store = store()
        store.faults.failAlways("read", FakeFault.Unavailable)
        store.faults.failNext("read", FakeFault.Failed("first"), times = 2)

        assertThat(store.read(path)).isEqualTo(NvReadResult.Error("first"))
        assertThat(store.read(path)).isEqualTo(NvReadResult.Error("first"))
        assertThat(store.read(path)).isEqualTo(NvReadResult.Error("not available"))
        store.faults.clear("read")
        assertThat(store.read(path)).isEqualTo(NvReadResult.Absent)
    }

    @Test
    fun clearWithoutMethodRemovesAllFaults() = runTest {
        val store = store()
        store.faults.failAlways("read", FakeFault.Unavailable)
        store.faults.failNext("stat", FakeFault.Unavailable)
        store.faults.clear()
        assertThat(store.read(path)).isEqualTo(NvReadResult.Absent)
        assertThat(store.stat(path)).isNull()
    }

    @Test
    fun faultsRefuseUnknownMethodsAndBadCounts() {
        val faults = FakeFaults(setOf("m"))
        assertFailsWith<IllegalArgumentException> { faults.failNext("typo", FakeFault.Timeout) }
        assertFailsWith<IllegalArgumentException> { faults.failAlways("typo", FakeFault.Timeout) }
        assertFailsWith<IllegalArgumentException> { faults.failNext("m", FakeFault.Timeout, times = 0) }
        assertFailsWith<IllegalArgumentException> { faults.clear("typo") }
    }

    @Test
    fun faultsMapToControlResults() = runTest {
        assertThat(FakeFault.Timeout.toControlResult()).isEqualTo(ControlResult.Failed("timeout"))
        assertThat(FakeFault.Unavailable.toControlResult())
            .isEqualTo(ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "not available"))
        assertThat(FakeFault.Unsupported.toControlResult()).isEqualTo(ControlResult.Unsupported)
        assertThat(FakeFault.Refused(RefuseReason.RATE_LIMITED, "x").toControlResult())
            .isEqualTo(ControlResult.Refused(RefuseReason.RATE_LIMITED, "x"))
        assertThat(FakeFault.Failed("boom").toControlResult()).isEqualTo(ControlResult.Failed("boom"))
    }

    @Test
    fun hangSuspendsUntilTheCallerCancels() = runTest {
        val pending = async { FakeFault.Hang.toControlResult() }
        advanceUntilIdle()
        assertThat(pending.isActive).isTrue()
        pending.cancel()
        advanceUntilIdle()
        assertThat(pending.isCancelled).isTrue()
    }

    @Test
    fun faultsMapToCommandOutcomes() {
        assertThat(FakeFault.Timeout.toCommandOutcome()).isEqualTo(CommandOutcome.Timeout)
        assertThat(FakeFault.Hang.toCommandOutcome()).isEqualTo(CommandOutcome.Timeout)
        assertThat(FakeFault.Unavailable.toCommandOutcome())
            .isEqualTo(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "not available"))
        assertThat(FakeFault.Unsupported.toCommandOutcome()).isEqualTo(CommandOutcome.Unsupported)
        assertThat(FakeFault.Refused(RefuseReason.NOT_ALLOW_LISTED, "y").toCommandOutcome())
            .isEqualTo(CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "y"))
        assertThat(FakeFault.Failed("boom").toCommandOutcome()).isEqualTo(CommandOutcome.Failed("boom"))
    }

    @Test
    fun faultExceptionNamesTheMethodAndFault() {
        val error = FakeFaultException(FakeFault.Timeout, "stat")
        assertThat(error.message).isEqualTo("stat: timeout")
        assertThat(error.fault).isEqualTo(FakeFault.Timeout)
    }

    @Test
    fun canonicalPathRules() {
        assertThat(isCanonicalPath("/")).isTrue()
        assertThat(isCanonicalPath("/nv/item_files/a")).isTrue()
        listOf("", "nv/a", "/nv/", "/nv//a", "/nv/./a", "/nv/../a", "/nv/a\u0000").forEach {
            assertThat(isCanonicalPath(it)).isFalse()
        }
    }

    @Test
    fun sha256MatchesTheKnownDigestOfZeroBytes() {
        assertThat(sha256(ByteArray(0)).toLowerHex())
            .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        assertThat(sha256(byteArrayOf(1)).size).isEqualTo(32)
    }

    @Test
    fun fakeMetaSupportsTheCurrentApiLevel() {
        val meta = fakeMeta("x")
        assertThat(CORE_API_LEVEL in meta.apiLevels).isTrue()
        assertThat(meta.id).isEqualTo("x")
    }

    @Test
    fun defaultTxnCheckRefusesOnlyZero() {
        assertThat(DEFAULT_TXN_CHECK(TxnId(1))).isTrue()
        assertThat(DEFAULT_TXN_CHECK(TxnId(0))).isFalse()
        // The ID is unsigned 64-bit: -1 is the largest ID and is valid.
        assertThat(DEFAULT_TXN_CHECK(TxnId(-1))).isTrue()
        assertThat(DEFAULT_TXN_CHECK(TxnId(Long.MIN_VALUE))).isTrue()
    }

    @Test
    fun readBackMismatchMapsToFailedAndComparesBytes() = runTest {
        val fault = FakeFault.AppliedButReadBackDiffers(byteArrayOf(1))
        assertThat(fault.toControlResult()).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(fault.toCommandOutcome()).isEqualTo(CommandOutcome.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(fault.describe()).isEqualTo(READ_BACK_MISMATCH_TEXT)
        assertThat(fault).isEqualTo(FakeFault.AppliedButReadBackDiffers(byteArrayOf(1)))
        assertThat(fault).isNotEqualTo(FakeFault.AppliedButReadBackDiffers())
        assertThat(FakeFault.AppliedButReadBackDiffers()).isEqualTo(FakeFault.AppliedButReadBackDiffers(null))
    }

    @Test
    fun readBackMismatchKeepsItsOwnCopy() {
        val bytes = byteArrayOf(1)
        val fault = FakeFault.AppliedButReadBackDiffers(bytes)
        bytes[0] = 2
        fault.readBack!![0] = 3
        assertThat(fault.readBack!!.single()).isEqualTo(1.toByte())
    }
}
