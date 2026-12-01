package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.crypto.KeyStorageLevel
import dev.nightjar.mast.store.crypto.KeyStorageLevelReader
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DatabaseKeyLevelWiringModuleTest {

    private fun inSoftware(level: KeyStorageLevel, reads: IntArray = IntArray(1)): Boolean {
        var answer = false
        runTest {
            val source = keyLevelSourceOver({ reads[0]++; level }, StandardTestDispatcher(testScheduler))
            answer = source.inSoftware().first()
        }
        return answer
    }

    @Test
    fun onlyASoftwareKeyGivesTheLimitLine() {
        assertThat(inSoftware(KeyStorageLevel.SOFTWARE)).isTrue()
        assertThat(inSoftware(KeyStorageLevel.TEE)).isFalse()
        assertThat(inSoftware(KeyStorageLevel.STRONGBOX)).isFalse()
        assertThat(inSoftware(KeyStorageLevel.UNKNOWN)).isFalse()
    }

    @Test
    fun theKeystoreIsReadOncePerCollection() {
        val reads = IntArray(1)
        inSoftware(KeyStorageLevel.TEE, reads)
        assertThat(reads[0]).isEqualTo(1)
    }
}
