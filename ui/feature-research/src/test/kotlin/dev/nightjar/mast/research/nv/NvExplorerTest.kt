package dev.nightjar.mast.research.nv

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class NvExplorerTest {
    private class Efs : EfsReader {
        val reads = mutableListOf<String>()
        override suspend fun list(path: String): List<EfsEntry> {
            reads += "list:$path"
            return when (path) {
                "/" -> listOf(
                    EfsEntry("nv", "/nv", true, null),
                    EfsEntry("..", "/..", true, null),
                    EfsEntry("policyman", "/policyman", true, null),
                    EfsEntry("a.bin", "/a.bin", false, 4),
                )
                "/data" -> throw EfsReadException(EfsFailure.NOT_ALLOWED, "refused: path_not_allowed")
                else -> error("no such folder")
            }
        }

        override suspend fun read(path: String, maxBytes: Int): ByteArray {
            reads += "read:$path"
            if (path == "/slow.bin") throw EfsReadException(EfsFailure.NO_ANSWER, "timeout")
            return byteArrayOf(0x34, 0x12, 0, 0)
        }
    }

    private class Rules : ProfileNvRules {
        override fun policy(path: String) = when (path) {
            "/a.bin" -> NvPolicy(allowListed = true, encoding = NvEncoding.U16, label = "Test item")
            "/policyman" -> NvPolicy(allowListed = false, encoding = null, label = null)
            else -> NvPolicy(false, null, null)
        }
    }

    private class Audit : ResearchAuditLog {
        val rows = mutableListOf<Triple<String, String, Boolean>>()
        override suspend fun record(tool: String, target: String, isWrite: Boolean) {
            rows += Triple(tool, target, isWrite)
        }
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun theRootListsFoldersFirstAndDropsDotEntries() = runTest {
        val vm = NvExplorerViewModel(Optional.of(Efs()), Optional.of(Rules()), Optional.empty())
        vm.uiState.test {
            val dir = expectMostRecentItem().dir as DirState.Listed
            assertThat(dir.entries.map { it.name }).containsExactly("nv", "policyman", "a.bin").inOrder()
        }
    }

    @Test
    fun aFileShowsItsDecodedValueAndBadgesAndEveryReadIsAuditedAsARead() = runTest {
        val audit = Audit()
        val vm = NvExplorerViewModel(Optional.of(Efs()), Optional.of(Rules()), Optional.of(audit))
        vm.uiState.test {
            val root = expectMostRecentItem()
            vm.openFile((root.dir as DirState.Listed).entries.last())
            val opened = expectMostRecentItem()
            val file = opened.file as FileState.Read
            assertThat(file.decoded).isEqualTo("4660")
            assertThat(file.policy?.allowListed).isTrue()
            assertThat(opened.writesLocked).isTrue()
        }
        assertThat(audit.rows).containsExactly(
            Triple("nv_explorer", "/", false),
            Triple("nv_explorer", "/a.bin", false),
        ).inOrder()
    }

    @Test
    fun aFailedListingSaysSoAndUpReturnsToTheParent() = runTest {
        val vm = NvExplorerViewModel(Optional.of(Efs()), Optional.empty(), Optional.empty())
        vm.uiState.test {
            vm.open("/nv")
            assertThat(expectMostRecentItem().dir).isEqualTo(DirState.Failed(EfsFailure.FAILED))
            vm.up()
            assertThat(expectMostRecentItem().path).isEqualTo("/")
        }
    }

    @Test
    fun aFailedListingKeepsTheReasonThatTheReaderGave() = runTest {
        val vm = NvExplorerViewModel(Optional.of(Efs()), Optional.empty(), Optional.empty())
        vm.uiState.test {
            vm.open("/data")
            assertThat(expectMostRecentItem().dir).isEqualTo(DirState.Failed(EfsFailure.NOT_ALLOWED))
        }
    }

    @Test
    fun aFailedFileReadKeepsTheReasonThatTheReaderGave() = runTest {
        val vm = NvExplorerViewModel(Optional.of(Efs()), Optional.empty(), Optional.empty())
        vm.uiState.test {
            expectMostRecentItem()
            vm.openFile(EfsEntry("slow.bin", "/slow.bin", false, 4))
            assertThat(expectMostRecentItem().file).isEqualTo(FileState.Failed(EfsFailure.NO_ANSWER))
        }
    }

    @Test
    fun everyFailureReasonHasItsOwnMessage() {
        val messages = EfsFailure.entries.map(::failureText)
        assertThat(messages.toSet()).hasSize(EfsFailure.entries.size)
    }

    @Test
    fun unsafePathsAreRefused() {
        assertThat(NvFormat.isSafePath("/nv/item_files/modem")).isTrue()
        assertThat(NvFormat.isSafePath("/")).isTrue()
        assertThat(NvFormat.isSafePath("/nv/../data")).isFalse()
        assertThat(NvFormat.isSafePath("nv")).isFalse()
        assertThat(NvFormat.isSafePath("/nv//x")).isFalse()
        assertThat(NvFormat.isSafePath("/nv\u0000x")).isFalse()
        assertThat(NvFormat.parent("/nv/item")).isEqualTo("/nv")
        assertThat(NvFormat.parent("/nv")).isEqualTo("/")
        assertThat(NvFormat.parent("/")).isNull()
    }

    @Test
    fun valuesDecodeLittleEndianAndHexDumpsAlign() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertThat(NvFormat.decode(bytes, NvEncoding.U32)).isEqualTo("4294967295")
        assertThat(NvFormat.decode(bytes, NvEncoding.I32)).isEqualTo("-1")
        assertThat(NvFormat.decode(byteArrayOf(1), NvEncoding.U16)).isNull()
        assertThat(NvFormat.decode(byteArrayOf(0b101), NvEncoding.BITMASK)).isEqualTo("0, 2")
        assertThat(NvFormat.decode("ab\u0000c".toByteArray(), NvEncoding.ASCII)).isEqualTo("ab")
        assertThat(NvFormat.hexDump("AB".toByteArray()).single()).isEqualTo("0000  41 42" + " ".repeat(42) + "  AB")
    }

    @Test
    fun withoutTheBridgeTheExplorerIsNotAvailable() = runTest {
        val vm = NvExplorerViewModel(Optional.empty(), Optional.empty(), Optional.empty())
        assertThat(vm.uiState.value.available).isFalse()
    }
}
