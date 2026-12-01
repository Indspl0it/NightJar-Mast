package dev.nightjar.mast.dal.api.fakes

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class FakeNvStoreTest {
    private val writable = "/nv/item_files/test/writable"
    private val readOnly = "/nv/item_files/test/read_only"
    private val banned = "/nv/item_files/banned"
    private val old = byteArrayOf(1)
    private val new = byteArrayOf(2, 3)
    private val txn = TxnId(42)

    private fun store() = FakeNvStore(
        files = mapOf(writable to old, readOnly to byteArrayOf(5), "$banned/inner" to byteArrayOf(6)),
        allowList = listOf(
            NvAllowListEntry(writable, writable = true, maxBytes = 4, appliesLive = false),
            NvAllowListEntry(readOnly, writable = false, maxBytes = 4, appliesLive = false),
        ),
    )

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun writeWithAllChecksPassingStoresAndReadsBack() = runTest {
        val store = store()
        val result = store.write(writable, new, ExpectPrev.Value(old), txn)

        assertThat(result).isEqualTo(ControlResult.Done(new))
        assertThat(store.contentOf(writable)!!.toList()).isEqualTo(new.toList())
        assertThat(store.read(writable)).isEqualTo(NvReadResult.Present(new))
        assertThat(store.callLog.txns()).containsExactly(txn)
    }

    @Test
    fun expectPrevBySha256AndAbsentWork() = runTest {
        val store = store()
        assertThat(store.write(writable, new, ExpectPrev.Sha256(sha256(old)), txn))
            .isInstanceOf(ControlResult.Done::class.java)
        assertThat(store.delete(writable, ExpectPrev.Value(new), txn)).isEqualTo(ControlResult.Done(null))
        assertThat(store.read(writable)).isEqualTo(NvReadResult.Absent)
        assertThat(store.write(writable, old, ExpectPrev.Absent, txn))
            .isEqualTo(ControlResult.Done(old))
    }

    @Test
    fun invalidTxnIsRefusedBeforeAnyOtherCheck() = runTest {
        val store = store()
        assertThat(store.write(writable, new, ExpectPrev.Value(old), TxnId(0)).reason())
            .isEqualTo(RefuseReason.NO_TXN)
        store.txnCheck = { it == TxnId(9) }
        assertThat(store.write(writable, new, ExpectPrev.Value(old), txn).reason())
            .isEqualTo(RefuseReason.NO_TXN)
        assertThat(store.write(writable, new, ExpectPrev.Value(old), TxnId(9)))
            .isInstanceOf(ControlResult.Done::class.java)
    }

    @Test
    fun pathsOffTheAllowListReadOnlyOrNonCanonicalAreRefused() = runTest {
        val store = store()
        assertThat(store.write("/nv/item_files/other", new, ExpectPrev.Absent, txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(store.write(readOnly, new, ExpectPrev.Value(byteArrayOf(5)), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        // A spelling that reaches another file through ".." never passes.
        assertThat(store.write("$writable/../../banned/inner", new, ExpectPrev.Absent, txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(store.write("/", new, ExpectPrev.Absent, txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
    }

    @Test
    fun valueLargerThanTheLimitIsRefused() = runTest {
        val store = store()
        assertThat(store.write(writable, ByteArray(5), ExpectPrev.Value(old), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(store.write(writable, ByteArray(4), ExpectPrev.Value(old), txn))
            .isInstanceOf(ControlResult.Done::class.java)
    }

    @Test
    fun emptyValueIsAValidWrite() = runTest {
        val store = store()
        assertThat(store.write(writable, ByteArray(0), ExpectPrev.Value(old), txn))
            .isEqualTo(ControlResult.Done(ByteArray(0)))
    }

    @Test
    fun expectPrevMismatchIsRefused() = runTest {
        val store = store()
        assertThat(store.write(writable, new, ExpectPrev.Value(new), txn).reason())
            .isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(store.write(writable, new, ExpectPrev.Absent, txn).reason())
            .isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(store.write(writable, new, ExpectPrev.Sha256(sha256(new)), txn).reason())
            .isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(store.contentOf(writable)!!.toList()).isEqualTo(old.toList())
    }

    @Test
    fun deleteOfAnAbsentFileWithExpectAbsentIsDone() = runTest {
        val store = store()
        store.delete(writable, ExpectPrev.Value(old), txn)
        assertThat(store.delete(writable, ExpectPrev.Absent, txn))
            .isEqualTo(ControlResult.Done(null))
    }

    @Test
    fun injectedFaultsGiveTheirResultAndChangeNothing() = runTest {
        val store = store()
        store.faults.failNext("write", FakeFault.Timeout)
        assertThat(
            store.write(writable, new, ExpectPrev.Value(old), txn),
        ).isEqualTo(ControlResult.Failed("timeout"))
        store.faults.failNext("write", FakeFault.Unavailable)
        assertThat(store.write(writable, new, ExpectPrev.Value(old), txn).reason())
            .isEqualTo(RefuseReason.NOT_AVAILABLE)
        store.faults.failNext("delete", FakeFault.Refused(RefuseReason.RATE_LIMITED))
        assertThat(store.delete(writable, ExpectPrev.Value(old), txn).reason())
            .isEqualTo(RefuseReason.RATE_LIMITED)
        assertThat(store.contentOf(writable)!!.toList()).isEqualTo(old.toList())
    }

    @Test
    fun readFaultsGiveErrorAndStatListFaultsThrow() = runTest {
        val store = store()
        store.faults.failNext("read", FakeFault.Timeout)
        assertThat(store.read(writable)).isEqualTo(NvReadResult.Error("timeout"))
        store.faults.failNext("stat", FakeFault.Unavailable)
        assertFailsWith<FakeFaultException> { store.stat(writable) }
        store.faults.failNext("list", FakeFault.Failed("io"))
        assertFailsWith<FakeFaultException> { store.list("/nv") }
    }

    @Test
    fun hangOnReadSuspendsUntilCancelled() = runTest {
        val store = store()
        store.faults.failNext("read", FakeFault.Hang)
        val pending = async { store.read(writable) }
        advanceUntilIdle()
        assertThat(pending.isActive).isTrue()
        pending.cancel()
    }

    @Test
    fun statAndListDescribeFilesAndImpliedDirectories() = runTest {
        val store = store()
        assertThat(store.stat(writable)!!.sizeBytes).isEqualTo(1L)
        assertThat(store.stat(writable)!!.mode).isEqualTo(FakeNvStore.FILE_MODE)
        assertThat(store.stat("/nv/item_files")!!.isDirectory).isTrue()
        assertThat(store.stat("/nv/none")).isNull()
        assertThat(store.stat("/nv//item_files")).isNull()
        assertThat(store.list("/nv/item_files")).containsExactly(
            NvEntry("banned", "/nv/item_files/banned", isDirectory = true),
            NvEntry("test", "/nv/item_files/test", isDirectory = true),
        ).inOrder()
        assertThat(store.list("/").map { it.name }).containsExactly("nv")
        assertThat(store.list("/missing")).isEmpty()
        assertThat(store.list("bad")).isEmpty()
    }

    @Test
    fun nonCanonicalReadIsAnError() = runTest {
        assertThat(store().read("/nv/../x")).isInstanceOf(NvReadResult.Error::class.java)
    }

    @Test
    fun storedAndReturnedBytesAreCopies() = runTest {
        val input = byteArrayOf(7)
        val store = FakeNvStore(files = mapOf(writable to input))
        input[0] = 0
        val read = store.read(writable) as NvReadResult.Present
        read.bytes[0] = 1
        assertThat(store.contentOf(writable)!!.toList()).containsExactly(7.toByte())
    }

    @Test
    fun constructorRejectsDuplicateAndNonCanonicalPaths() {
        val entry = NvAllowListEntry(writable, writable = true, maxBytes = 1, appliesLive = true)
        assertFailsWith<IllegalArgumentException> { FakeNvStore(allowList = listOf(entry, entry)) }
        assertFailsWith<IllegalArgumentException> { FakeNvStore(allowList = listOf(entry.copy(path = "/a/"))) }
        assertFailsWith<IllegalArgumentException> { FakeNvStore(files = mapOf("relative" to old)) }
        assertFailsWith<IllegalArgumentException> { FakeNvStore(files = mapOf("/" to old)) }
    }

    @Test
    fun allowListIsRecordedAndReturned() {
        val store = store()
        assertThat(store.allowList().map { it.path }).containsExactly(writable, readOnly).inOrder()
        assertThat(store.callLog.methods()).containsExactly("allowList")
    }

    @Test
    fun sameScriptGivesTheSameResults() = runTest {
        suspend fun script(): List<Any?> {
            val store = store()
            return listOf(
                store.write(writable, new, ExpectPrev.Value(old), txn),
                store.write(writable, new, ExpectPrev.Value(old), txn),
                store.read(writable),
                store.list("/nv/item_files/test"),
            )
        }
        assertThat(script()).isEqualTo(script())
    }

    @Test
    fun readBackMismatchKeepsTheCorruptValueAndFails() = runTest {
        val store = store()
        store.faults.failNext("write", FakeFault.AppliedButReadBackDiffers(byteArrayOf(7, 7)))
        assertThat(store.write(writable, new, ExpectPrev.Value(old), txn))
            .isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(store.contentOf(writable)!!.toList()).containsExactly(7.toByte(), 7.toByte()).inOrder()
        assertThat(store.originalOf(writable)!!.toList()).isEqualTo(old.toList())
    }

    @Test
    fun readBackMismatchWithoutCorruptValueKeepsTheNewValue() = runTest {
        val store = store()
        store.faults.failNext("write", FakeFault.AppliedButReadBackDiffers())
        assertThat(store.write(writable, new, ExpectPrev.Value(old), txn))
            .isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(store.contentOf(writable)!!.toList()).isEqualTo(new.toList())
    }

    @Test
    fun readBackMismatchOnDeleteLeavesTheCorruptValueOrRemovesTheFile() = runTest {
        val store = store()
        store.faults.failNext("delete", FakeFault.AppliedButReadBackDiffers(byteArrayOf(8)))
        assertThat(store.delete(writable, ExpectPrev.Value(old), txn))
            .isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(store.contentOf(writable)!!.single()).isEqualTo(8.toByte())
        store.faults.failNext("delete", FakeFault.AppliedButReadBackDiffers())
        store.delete(writable, ExpectPrev.Value(byteArrayOf(8)), txn)
        assertThat(store.contentOf(writable)).isNull()
    }

    @Test
    fun readBackMismatchStillRunsTheGuardChecks() = runTest {
        val store = store()
        store.faults.failNext("write", FakeFault.AppliedButReadBackDiffers(byteArrayOf(7)))
        assertThat(store.write(readOnly, new, ExpectPrev.Value(byteArrayOf(5)), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(store.contentOf(readOnly)!!.single()).isEqualTo(5.toByte())
    }
}
