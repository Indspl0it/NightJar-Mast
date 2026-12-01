package dev.nightjar.mast.app.wiring.health

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreStorageUseSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(db: Long?, folder: File) = StoreStorageUseSource({ db }, { folder }, Dispatchers.Unconfined)

    @Test
    fun `the database and the slices add up`() = runTest {
        val slices = tmp.newFolder("slices")
        File(slices, "a").writeBytes(ByteArray(100))
        File(slices, "b").writeBytes(ByteArray(50))
        File(slices, "nested").mkdir()
        assertEquals(1_150L, source(1_000L, slices).bytes())
    }

    @Test
    fun `a missing slices folder with a seen database counts the database only`() = runTest {
        assertEquals(1_000L, source(1_000L, File(tmp.root, "none")).bytes())
    }

    @Test
    fun `nothing seen is not known, never zero`() = runTest {
        assertNull(source(null, File(tmp.root, "none")).bytes())
    }

    @Test
    fun `slices without a seen database still count`() = runTest {
        val slices = tmp.newFolder("slices")
        File(slices, "a").writeBytes(ByteArray(10))
        assertEquals(10L, source(null, slices).bytes())
    }
}
