package dev.nightjar.mast.alerts.settings

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.settings.proto.AlertFrequency as ProtoFrequency
import dev.nightjar.mast.alerts.settings.proto.AlertSettingsProto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

// Robolectric, not a plain JVM test: DataStore replaces its file with an atomic move only when
// Build.VERSION.SDK_INT is 26 or more. The plain unit-test android.jar reports 0, so DataStore
// falls back to File.renameTo, which cannot replace an existing file on Windows ("Unable to
// rename ... .tmp"). Robolectric reports the real SDK level, as a device does.
@RunWith(RobolectricTestRunner::class)
class AlertSettingsStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newStore(name: String = "alert_settings.pb") =
        DataStoreAlertSettingsStore.create(folder.root.resolve(name), scope)

    @Test
    fun defaultsAreBalancedAndEightOClock() = runTest {
        val settings = newStore().settings.first()
        assertThat(settings.frequency).isEqualTo(AlertFrequency.BALANCED)
        assertThat(settings.digestMinuteOfDay).isEqualTo(8 * 60)
        assertThat(settings.digestHour).isEqualTo(8)
        assertThat(settings.digestMinute).isEqualTo(0)
    }

    @Test
    fun frequencyRoundTripsForEveryValue() = runTest {
        AlertFrequency.entries.forEach { frequency ->
            val store = newStore("frequency_$frequency.pb")
            store.setFrequency(frequency)
            assertThat(store.settings.first().frequency).isEqualTo(frequency)
        }
    }

    @Test
    fun digestTimeRoundTripsIncludingMidnight() = runTest {
        val store = newStore()
        store.setDigestMinuteOfDay(AlertSettings.digestAt(6, 45))
        assertThat(store.settings.first().digestMinuteOfDay).isEqualTo(6 * 60 + 45)
        store.setDigestMinuteOfDay(0)
        assertThat(store.settings.first().digestMinuteOfDay).isEqualTo(0)
    }

    @Test
    fun settingsPersistAcrossStoreInstances() {
        runBlocking {
            val first = DataStoreAlertSettingsStore.create(folder.root.resolve("keep.pb"), scope)
            first.setFrequency(AlertFrequency.FEWER)
            first.setDigestMinuteOfDay(7 * 60 + 30)
        }
        // A second store on a second scope reads the same file after the first scope closes.
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reread = runBlocking {
            DataStoreAlertSettingsStore.create(folder.root.resolve("keep.pb"), scope).settings.first()
        }
        assertThat(reread).isEqualTo(AlertSettings(AlertFrequency.FEWER, 7 * 60 + 30))
    }

    @Test
    fun changingOneFieldKeepsTheOther() = runTest {
        val store = newStore()
        store.setDigestMinuteOfDay(9 * 60)
        store.setFrequency(AlertFrequency.MORE)
        assertThat(store.settings.first()).isEqualTo(AlertSettings(AlertFrequency.MORE, 9 * 60))
    }

    @Test
    fun settingsFlowEmitsEachChange() = runTest {
        val store = newStore()
        store.settings.test {
            assertThat(awaitItem().frequency).isEqualTo(AlertFrequency.BALANCED)
            store.setFrequency(AlertFrequency.MORE)
            assertThat(awaitItem().frequency).isEqualTo(AlertFrequency.MORE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun serializerRoundTripsAMessage() = runTest {
        val original = AlertSettingsProto(
            frequency = ProtoFrequency.ALERT_FREQUENCY_FEWER,
            digest_minute_of_day = 1439,
        )
        val out = ByteArrayOutputStream()
        AlertSettingsSerializer.writeTo(original, out)
        val back = AlertSettingsSerializer.readFrom(ByteArrayInputStream(out.toByteArray()))
        assertThat(back).isEqualTo(original)
    }

    @Test
    fun emptyFileReadsAsDefaults() = runTest {
        val read = AlertSettingsSerializer.readFrom(ByteArrayInputStream(ByteArray(0)))
        assertThat(AlertSettingsMapper.toDomain(read)).isEqualTo(AlertSettings())
    }

    @Test
    fun unsetFieldsMapToDefaults() {
        val settings = AlertSettingsMapper.toDomain(AlertSettingsProto())
        assertThat(settings).isEqualTo(AlertSettings())
    }

    @Test
    fun outOfRangeStoredTimeFallsBackToDefault() {
        val settings = AlertSettingsMapper.toDomain(AlertSettingsProto(digest_minute_of_day = 5000))
        assertThat(settings.digestMinuteOfDay).isEqualTo(AlertSettings.DEFAULT_DIGEST_MINUTE_OF_DAY)
    }

    @Test
    fun corruptFileResetsToDefaults() = runTest {
        val file = folder.root.resolve("corrupt.pb")
        file.writeBytes(byteArrayOf(0x0A, 0x7F, 0x01))
        val store = DataStoreAlertSettingsStore.create(file, scope)
        assertThat(store.settings.first()).isEqualTo(AlertSettings())
    }

    @Test
    fun storeRejectsBadDigestTimeAndKeepsOldValue() = runTest {
        val store = newStore()
        store.setDigestMinuteOfDay(9 * 60)
        val result = runCatching { store.setDigestMinuteOfDay(1440) }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(store.settings.first().digestMinuteOfDay).isEqualTo(9 * 60)
    }

    @Test
    fun invalidDigestTimeIsRejected() {
        val result = runCatching { AlertSettings(digestMinuteOfDay = 1440) }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun noQuietHoursFieldExists() {
        val names = AlertSettingsProto::class.java.declaredFields.map { it.name.lowercase() }
        assertThat(names.none { it.contains("quiet") }).isTrue()
    }
}
