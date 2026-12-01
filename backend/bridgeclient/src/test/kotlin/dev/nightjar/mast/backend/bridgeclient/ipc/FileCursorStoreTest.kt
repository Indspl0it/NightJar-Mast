package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileCursorStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun store(name: String = "cursor"): Pair<File, FileCursorStore> {
        val file = File(folder.root, name)
        return file to FileCursorStore(file)
    }

    @Test
    fun nothingStoredLoadsNull() {
        assertThat(store().second.load()).isNull()
    }

    @Test
    fun aSavedValueLoadsAgainFromANewStore() {
        val (file, first) = store()
        assertThat(first.save(12_345L)).isTrue()
        assertThat(FileCursorStore(file).load()).isEqualTo(12_345L)
        first.close()
    }

    @Test
    fun aSmallerValueAfterALargerOneIsNotMixedWithOldDigits() {
        val (file, store) = store()
        assertThat(store.save(9_876_543_210L)).isTrue()
        assertThat(store.save(7L)).isTrue()
        assertThat(FileCursorStore(file).load()).isEqualTo(7L)
        assertThat(file.length()).isAtMost(32L)
        store.close()
    }

    @Test
    fun theLargestValueRoundTrips() {
        val (file, store) = store()
        assertThat(store.save(Long.MAX_VALUE)).isTrue()
        assertThat(FileCursorStore(file).load()).isEqualTo(Long.MAX_VALUE)
        store.close()
    }

    @Test
    fun aNegativeValueIsRefusedAndTheOldOneStays() {
        val (file, store) = store()
        assertThat(store.save(5L)).isTrue()
        assertThat(store.save(-1L)).isFalse()
        assertThat(FileCursorStore(file).load()).isEqualTo(5L)
        store.close()
    }

    @Test
    fun anOldFormatFileWithoutPaddingStillLoads() {
        val file = File(folder.root, "old")
        file.writeText("42")
        assertThat(FileCursorStore(file).load()).isEqualTo(42L)
    }

    @Test
    fun anOldFormatFileIsOverwrittenWhole() {
        val file = File(folder.root, "old")
        file.writeText("123456789012345")
        val store = FileCursorStore(file)
        assertThat(store.save(3L)).isTrue()
        assertThat(store.load()).isEqualTo(3L)
        store.close()
    }

    @Test
    fun garbageOrAnOversizedFileLoadsNull() {
        val bad = File(folder.root, "bad")
        bad.writeText("not a number")
        assertThat(FileCursorStore(bad).load()).isNull()
        val big = File(folder.root, "big")
        big.writeText("1".repeat(64))
        assertThat(FileCursorStore(big).load()).isNull()
    }

    @Test
    fun aSaveAfterCloseOpensTheFileAgain() {
        val (file, store) = store()
        assertThat(store.save(1L)).isTrue()
        store.close()
        assertThat(store.save(2L)).isTrue()
        assertThat(FileCursorStore(file).load()).isEqualTo(2L)
        store.close()
    }

    @Test
    fun aFolderThatIsMissingFailsTheSaveWithoutThrowing() {
        val store = FileCursorStore(File(folder.root, "missing/cursor"))
        assertThat(store.save(1L)).isFalse()
        assertThat(store.save(2L)).isFalse()
    }
}
