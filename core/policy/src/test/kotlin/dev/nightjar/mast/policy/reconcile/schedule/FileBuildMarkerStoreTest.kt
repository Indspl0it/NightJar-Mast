package dev.nightjar.mast.policy.reconcile.schedule

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileBuildMarkerStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun store(file: File) = FileBuildMarkerStore(file, Dispatchers.Unconfined)

    @Test
    fun `a stored marker reads back and a missing file reads as none`() = runTest {
        val file = File(folder.root, "policy/build_marker.json")
        val store = store(file)
        assertThat(store.load()).isNull()
        store.save(BuildMarker("phone/build/1", "MPSS.TEST.1"))
        assertThat(store.load()).isEqualTo(BuildMarker("phone/build/1", "MPSS.TEST.1"))
        store.save(BuildMarker("phone/build/2", null))
        assertThat(store(file).load()).isEqualTo(BuildMarker("phone/build/2", null))
        assertThat(File(file.parentFile, file.name + ".tmp").exists()).isFalse()
    }

    @Test
    fun `a damaged or too large file reads as none`() = runTest {
        val file = folder.newFile("marker.json")
        file.writeText("{not json")
        assertThat(store(file).load()).isNull()
        file.writeText("{\"fingerprint\": " + "\"" + "x".repeat(5_000) + "\"}")
        assertThat(store(file).load()).isNull()
        file.writeText("{\"fingerprint\": \"phone/build/1\", \"later_field\": 3}")
        assertThat(store(file).load()).isEqualTo(BuildMarker("phone/build/1", null))
    }
}
