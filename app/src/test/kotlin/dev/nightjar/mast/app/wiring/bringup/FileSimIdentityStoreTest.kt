package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.aosp.sim.StoredIdentity
import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.toByteString
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileSimIdentityStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val identity = StoredIdentity(
        present = true,
        iccidHash = IdHash(value_ = ByteArray(16) { it.toByte() }.toByteString()),
        subscriptionId = 3,
        esim = false,
        homePlmn = Plmn("001", "01"),
    )

    @Test
    fun savedIdentitiesLoadBackTheSame() {
        val store = FileSimIdentityStore(File(folder.root, "ids.txt"))
        val absent = StoredIdentity(present = false, iccidHash = null, subscriptionId = null, esim = true, homePlmn = null)
        store.save(mapOf(0 to identity, 1 to absent))

        assertThat(store.load()).containsExactly(0, identity, 1, absent)
    }

    @Test
    fun aMissingFileLoadsEmpty() {
        assertThat(FileSimIdentityStore(File(folder.root, "none.txt")).load()).isEmpty()
    }

    @Test
    fun badLinesAreSkipped() {
        val file = File(folder.root, "ids.txt")
        file.writeText(
            listOf(
                "x|1||||||",
                "9|1||||",
                "0|2||||||",
                "0|1|zz||0||",
                "1|1||||999|1",
                FileSimIdentityStore.format(2, identity),
            ).joinToString("\n"),
        )
        assertThat(FileSimIdentityStore(file).load()).containsExactly(2, identity)
    }

    @Test
    fun slotsOutsideTheRangeAreNotSaved() {
        val store = FileSimIdentityStore(File(folder.root, "ids.txt"))
        store.save(mapOf(-1 to identity, FileSimIdentityStore.MAX_SLOTS to identity, 0 to identity))
        assertThat(store.load().keys).containsExactly(0)
    }
}
