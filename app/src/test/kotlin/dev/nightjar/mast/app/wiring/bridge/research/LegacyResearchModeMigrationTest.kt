package dev.nightjar.mast.app.wiring.bridge.research

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LegacyResearchModeMigrationTest {
    private class Legacy(var present: Boolean, var on: Boolean) : LegacyResearchMode {
        override suspend fun present() = present
        override suspend fun clear() { present = false }
    }

    @Test
    fun `an old on is removed and not taken over`() = runTest {
        val legacy = Legacy(present = true, on = true)
        LegacyResearchModeMigration(legacy).run()
        assertThat(legacy.present).isFalse()
    }

    @Test
    fun `an old off is removed`() = runTest {
        val legacy = Legacy(present = true, on = false)
        LegacyResearchModeMigration(legacy).run()
        assertThat(legacy.present).isFalse()
    }

    @Test
    fun `no old key does nothing`() = runTest {
        val legacy = Legacy(present = false, on = false)
        LegacyResearchModeMigration(legacy).run()
        assertThat(legacy.present).isFalse()
    }
}
