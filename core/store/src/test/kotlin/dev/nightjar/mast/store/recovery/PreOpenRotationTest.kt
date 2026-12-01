package dev.nightjar.mast.store.recovery

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The file steps that the database provider runs before the store builds its database. */
class PreOpenRotationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val db: File get() = File(folder.root, NAME)
    private val marker: File get() = PendingRecoveryMarker.of(db)

    @Test
    fun withoutAMarkerNothingMoves() {
        db.writeText("data")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.NONE)

        assertThat(db.readText()).isEqualTo("data")
        assertThat(folder.root.list().orEmpty().toList()).containsExactly(NAME)
    }

    @Test
    fun anEmptyMarkerMovesTheMainAndSideFilesAndRecordsTheMove() {
        db.writeText("data")
        File(folder.root, "$NAME-wal").writeText("log")
        File(folder.root, "$NAME-shm").writeText("shm")
        marker.createNewFile()

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.MOVED)

        val moved = File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}$NOW")
        assertThat(db.exists()).isFalse()
        assertThat(moved.readText()).isEqualTo("data")
        assertThat(File(folder.root, "${moved.name}-wal").readText()).isEqualTo("log")
        assertThat(File(folder.root, "${moved.name}-shm").readText()).isEqualTo("shm")
        assertThat(File(folder.root, "$NAME-wal").exists()).isFalse()
        assertThat(marker.readText()).isEqualTo(moved.name)
        assertThat(PendingRecoveryMarker.recordedRotation(db)).isEqualTo(moved)
    }

    @Test
    fun aRecordedMoveLeavesTheNewerMainFileAlone() {
        val moved = File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}1")
        moved.writeText("old")
        marker.writeText(moved.name)
        db.writeText("newer")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.ALREADY_MOVED)

        assertThat(db.readText()).isEqualTo("newer")
        assertThat(marker.readText()).isEqualTo(moved.name)
    }

    @Test
    fun aStopBeforeTheMoveFinishesToTheRecordedName() {
        // A process stop after the marker was written and before any file moved.
        val recorded = File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}1")
        marker.writeText(recorded.name)
        db.writeText("data")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.MOVED)

        assertThat(db.exists()).isFalse()
        assertThat(recorded.readText()).isEqualTo("data")
        assertThat(File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}$NOW").exists()).isFalse()
        assertThat(PendingRecoveryMarker.recordedRotation(db)).isEqualTo(recorded)
    }

    @Test
    fun aStopAfterTheLogMovedAndBeforeTheMainFileKeepsThemTogether() {
        // The crash point: the marker names the target, the -wal file already moved there, the
        // -shm file and the main file are still at the main path.
        val recorded = File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}1")
        marker.writeText(recorded.name)
        File(folder.root, "${recorded.name}-wal").writeText("log")
        File(folder.root, "$NAME-shm").writeText("shm")
        db.writeText("data")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.MOVED)

        assertThat(recorded.readText()).isEqualTo("data")
        assertThat(File(folder.root, "${recorded.name}-wal").readText()).isEqualTo("log")
        assertThat(File(folder.root, "${recorded.name}-shm").readText()).isEqualTo("shm")
        assertThat(db.exists()).isFalse()
        assertThat(File(folder.root, "$NAME-shm").exists()).isFalse()
        // No second stamp was made.
        assertThat(folder.root.list().orEmpty().filter { it.contains("$NOW") }).isEmpty()
        assertThat(marker.readText()).isEqualTo(recorded.name)
    }

    @Test
    fun aRecordedNameWithNoMainFileAnywhereMovesNothing() {
        val recorded = File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}1")
        marker.writeText(recorded.name)
        File(folder.root, "${recorded.name}-wal").writeText("log")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.NONE)

        assertThat(File(folder.root, "${recorded.name}-wal").readText()).isEqualTo("log")
    }

    @Test
    fun aMarkerThatNamesAFileOutsideTheFolderCountsAsEmpty() {
        marker.writeText("../$NAME${CorruptFileRotator.CORRUPT_MARK}1")
        db.writeText("data")

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.MOVED)

        assertThat(PendingRecoveryMarker.recordedRotation(db)?.parentFile).isEqualTo(folder.root.absoluteFile)
    }

    @Test
    fun anEmptyMarkerWithoutAMainFileMovesNothing() {
        marker.createNewFile()

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.NONE)

        assertThat(marker.length()).isEqualTo(0L)
        assertThat(folder.root.list().orEmpty().toList()).containsExactly(marker.name)
    }

    @Test
    fun aStampInUseGetsACounter() {
        File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}$NOW").writeText("earlier")
        db.writeText("data")
        marker.createNewFile()

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.MOVED)

        assertThat(File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}$NOW-1").readText()).isEqualTo("data")
        assertThat(File(folder.root, "$NAME${CorruptFileRotator.CORRUPT_MARK}$NOW").readText()).isEqualTo("earlier")
    }

    @Test
    fun aFolderThatCannotTakeTheMarkerGivesFailedAndKeepsTheMainFile() {
        db.writeText("data")
        marker.createNewFile()
        // The temporary marker name is taken by a folder, so the marker cannot be written.
        File(marker.absolutePath + ".tmp").mkdir()

        assertThat(rotation().run()).isEqualTo(PreOpenRotation.Result.FAILED)

        assertThat(db.readText()).isEqualTo("data")
        assertThat(marker.length()).isEqualTo(0L)
    }

    private fun rotation() = PreOpenRotation(db, { NOW })

    private companion object {
        const val NAME = "mast.db"
        const val NOW = 1_795_338_000_000L
    }
}
