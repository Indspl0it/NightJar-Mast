package dev.nightjar.mast.app.wiring.recorder

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.recorder.runtime.RecorderPrefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class FilePreferenceStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val file: File get() = File(File(temp.root, "settings"), "settings.properties")

    private fun TestScope.store() = FilePreferenceStore(file, StandardTestDispatcher(testScheduler))

    @Test
    fun `an unset key reads its default`() = runTest {
        assertThat(store().get(RecorderPrefs.MONITORING_ON).first()).isTrue()
        assertThat(store().get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)
    }

    @Test
    fun `a set value reaches readers at once and survives a restart`() = runTest {
        val store = store()
        store.get(KeepHistoryPrefs.RAW_DAYS).test {
            assertThat(awaitItem()).isEqualTo(7)
            store.set(KeepHistoryPrefs.RAW_DAYS, 30)
            assertThat(awaitItem()).isEqualTo(30)
            // Setting the same value again emits nothing new.
            store.set(KeepHistoryPrefs.RAW_DAYS, 30)
            expectNoEvents()
        }
        store.set(RecorderPrefs.MONITORING_ON, false)

        val restarted = store()
        assertThat(restarted.get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(30)
        assertThat(restarted.get(RecorderPrefs.MONITORING_ON).first()).isFalse()
        assertThat(store.failedWrites).isEqualTo(0L)
        assertThat(file.parentFile?.list()?.toList()).containsExactly("settings.properties")
    }

    @Test
    fun `text that does not decode reads as the default`() = runTest {
        file.parentFile?.mkdirs()
        file.writeText("recorder.keep_raw_days=many\nrecorder.monitoring_on=maybe\nBad Name=1\n")

        val store = store()

        assertThat(store.get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)
        assertThat(store.get(RecorderPrefs.MONITORING_ON).first()).isTrue()
    }

    @Test
    fun `a damaged or too large file reads as empty`() = runTest {
        file.parentFile?.mkdirs()
        file.writeText("recorder.keep_raw_days=\\u00zz\n")
        assertThat(store().get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)

        file.writeBytes(ByteArray((FilePreferenceStore.MAX_FILE_BYTES + 1).toInt()) { 'a'.code.toByte() })
        assertThat(store().get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)
    }

    @Test
    fun `a failed write keeps the value in memory and is counted`() = runTest {
        // A file where the folder should be: the folder cannot be made.
        temp.newFile("settings")
        val store = store()

        store.set(KeepHistoryPrefs.RAW_DAYS, 14)

        assertThat(store.get(KeepHistoryPrefs.RAW_DAYS).first()).isEqualTo(14)
        assertThat(store.failedWrites).isEqualTo(1L)
    }

    @Test
    fun `a value over the limit is refused`() = runTest {
        val key = PrefKey("test.long_text", "", PrefCodec.STRING)

        assertFailsWith<IllegalArgumentException> {
            store().set(key, "x".repeat(FilePreferenceStore.MAX_VALUE_CHARS + 1))
        }
    }

    @Test
    fun `the keep history choice follows the settings and maps them to rules`() = runTest {
        val store = store()
        val choice = KeepHistoryChoice()
        backgroundScope.launch { choice.follow(store) }
        runCurrent()
        assertThat(choice.rawDays).isEqualTo(KeepHistoryPrefs.DEFAULT_RAW_DAYS)

        store.set(KeepHistoryPrefs.RAW_DAYS, 30)
        // A stored value that is not a choice gives the default.
        store.set(KeepHistoryPrefs.ROLLUP_DAYS, 5)
        runCurrent()

        assertThat(choice.rawDays).isEqualTo(30)
        assertThat(choice.rollupDays).isEqualTo(KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS)
        assertThat(choice.rules().first { it.table == "events" }.window.inWholeDays).isEqualTo(30L)
    }
}
