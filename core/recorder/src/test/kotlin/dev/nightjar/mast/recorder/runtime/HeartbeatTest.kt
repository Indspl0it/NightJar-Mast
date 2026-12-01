package dev.nightjar.mast.recorder.runtime

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HeartbeatTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val bootA = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"

    @Test
    fun aHeartbeatRoundTrips() {
        val beat = Heartbeat(bootA, wallMs = 1_700_000_000_000L, elapsedMs = 42_000L, stopped = false)

        assertThat(HeartbeatCodec.decode(HeartbeatCodec.encode(beat))).isEqualTo(beat)
        assertThat(HeartbeatCodec.decode(HeartbeatCodec.encode(beat.copy(bootId = null, stopped = true))))
            .isEqualTo(beat.copy(bootId = null, stopped = true))
    }

    @Test
    fun anInvalidBootIdIsWrittenAsUnknown() {
        val beat = Heartbeat("not-a-boot-id", wallMs = 1L, elapsedMs = 2L, stopped = false)

        assertThat(HeartbeatCodec.decode(HeartbeatCodec.encode(beat))?.bootId).isNull()
    }

    @Test
    fun damagedTextIsRefused() {
        val good = HeartbeatCodec.encode(Heartbeat(bootA, 1L, 2L, stopped = false))

        assertThat(HeartbeatCodec.decode("")).isNull()
        assertThat(HeartbeatCodec.decode(good.dropLast(1))).isNull()
        assertThat(HeartbeatCodec.decode(good.replace("stopped=0", "stopped=2"))).isNull()
        assertThat(HeartbeatCodec.decode(good.replace("wall_ms=1", "wall_ms=-1"))).isNull()
        assertThat(HeartbeatCodec.decode(good.replace("elapsed_ms=2", "elapsed_ms=x"))).isNull()
        assertThat(HeartbeatCodec.decode(good + "extra=1\n")).isNull()
        assertThat(HeartbeatCodec.decode(good.replace("nightjar-recorder-heartbeat 1", "other 1"))).isNull()
    }

    @Test
    fun theFileStoreReadsWhatItWrote() {
        val store = FileHeartbeatStore(File(folder.root, "recorder"))
        assertThat(store.read()).isEqualTo(HeartbeatRead.Missing)

        val beat = Heartbeat(bootA, 10L, 20L, stopped = false)
        store.write(beat)
        store.write(beat.copy(wallMs = 11L))

        assertThat(store.read()).isEqualTo(HeartbeatRead.Found(beat.copy(wallMs = 11L)))
        assertThat(File(folder.root, "recorder/heartbeat.tmp").exists()).isFalse()
    }

    @Test
    fun aDamagedOrOversizedFileIsUnreadable() {
        val dir = folder.newFolder("recorder")
        val file = File(dir, FileHeartbeatStore.FILE_NAME)
        val store = FileHeartbeatStore(dir)

        file.writeText("garbage")
        assertThat(store.read()).isEqualTo(HeartbeatRead.Unreadable)

        file.writeText("x".repeat(HeartbeatCodec.MAX_BYTES + 1))
        assertThat(store.read()).isEqualTo(HeartbeatRead.Unreadable)
    }

    @Test
    fun bootIdsAreValidated() {
        val file = folder.newFile("boot_id")
        file.writeText("0F1E2D3C-4B5A-6978-8796-A5B4C3D2E1F0\n")
        assertThat(FileBootIdSource(file).read()).isEqualTo(bootA)

        file.writeText("not a boot id\n")
        assertThat(FileBootIdSource(file).read()).isNull()

        assertThat(FileBootIdSource(File(folder.root, "missing")).read()).isNull()
    }

    @Test
    fun screenBroadcastsMapToTheScreenState() {
        assertThat(AndroidScreenStateSource.screenOnFor("android.intent.action.SCREEN_ON")).isTrue()
        assertThat(AndroidScreenStateSource.screenOnFor("android.intent.action.SCREEN_OFF")).isFalse()
        assertThat(AndroidScreenStateSource.screenOnFor("android.intent.action.USER_PRESENT")).isNull()
        assertThat(AndroidScreenStateSource.screenOnFor(null)).isNull()
    }
}
