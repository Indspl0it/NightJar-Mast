package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeEncryptedFiles
import dev.nightjar.mast.store.api.fake.FakeIdentifierHasher
import dev.nightjar.mast.store.api.fake.FakeStore
import dev.nightjar.mast.store.api.fake.FakeStoreHealth
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.test.assertFailsWith

class FakeStoreServicesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store = FakeStore(clock = { 1_000L })

    @Test
    fun pinRepositoryPinsRangesAndEvents() = runTest {
        val pins = store.pinRepository
        val simId = store.eventDao.upsertSim(sim())
        val userPin = pins.pinRange(100, 200, simId)
        assertThat(pins.isPinned(150, simId)).isTrue()
        assertThat(pins.isPinned(150, simId + 1)).isFalse()
        assertThat(pins.isPinned(201, simId)).isFalse()

        val incidentId = store.incidentDao.insertIncident(incident())
        pins.pinIncidentWindow(incidentId, 300, 400)
        assertThat(pins.isPinned(350, simId)).isTrue()
        val eventId = store.eventDao.insertEvents(listOf(event(1, 10))).single()
        pins.pinEvents(incidentId, listOf(eventId))
        assertThat(store.pinDao.isEventPinned(eventId)).isTrue()

        pins.observePins().test {
            val rows = awaitItem()
            assertThat(rows.map { it.reason }).containsExactly(PinReason.USER, PinReason.INCIDENT_WINDOW).inOrder()
            assertThat(rows.map { it.createdMs }).containsExactly(1_000L, 1_000L)
        }
        assertThat(pins.unpin(userPin)).isTrue()
        assertThat(pins.unpin(userPin)).isFalse()
        assertThat(pins.isPinned(150, simId)).isFalse()
    }

    @Test
    fun encryptedFilesRoundTripAndRejectTampering() {
        val files = FakeEncryptedFiles()
        val file = folder.newFile("slice.enc")
        files.sink(file).use { it.write("synthetic capture".encodeToByteArray()) }
        assertThat(file.readBytes().decodeToString()).doesNotContain("synthetic")
        assertThat(files.source(file).use { it.readBytes() }.decodeToString()).isEqualTo("synthetic capture")
        assertFailsWith<IOException> { FakeEncryptedFiles().source(file) }

        val bytes = file.readBytes()
        val last = bytes.lastIndex
        bytes[last] = (bytes[last].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertFailsWith<IOException> { files.source(file) }
        assertFailsWith<IOException> { files.source(folder.newFile("short.enc")) }
    }

    @Test
    fun hasherGivesStableHexOfTheFrozenLength() {
        val hasher = FakeIdentifierHasher()
        val hash = hasher.iccidHash("8901 0000 0000 0000 0001")
        assertThat(hash).hasLength(IdentifierHasher.HASH_LENGTH)
        assertThat(hash).matches("[0-9a-f]{32}")
        assertThat(hasher.iccidHash("8901-0000-0000-0000-0001")).isEqualTo(hash)
        assertThat(FakeIdentifierHasher("other".encodeToByteArray()).iccidHash("8901 0000 0000 0000 0001")).isNotEqualTo(hash)
        assertThat(hasher.bssidHash("AA:BB:CC:00:00:01")).isEqualTo(hasher.bssidHash("aa:bb:cc:00:00:01"))
        assertThat(hasher.ssidHash("Net")).isNotEqualTo(hasher.ssidHash("net"))
    }

    @Test
    fun storeHealthReportsTheStateATestSets() = runTest {
        val health = FakeStoreHealth()
        health.state.test {
            assertThat(awaitItem()).isEqualTo(StoreHealth.State.OPEN)
            health.set(StoreHealth.State.RECOVERING)
            assertThat(awaitItem()).isEqualTo(StoreHealth.State.RECOVERING)
            health.set(StoreHealth.State.CORRUPT)
            assertThat(awaitItem()).isEqualTo(StoreHealth.State.CORRUPT)
        }
    }
}
