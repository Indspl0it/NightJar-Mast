package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class EnforcementPortAdaptersTest {
    @Test
    fun theProfilePartitionsAreReadOnceAndAFailureGivesNone() {
        var reads = 0
        val list = ProfileBackupPartitions {
            reads++
            listOf("modemst1", "modemst2", "fsg", "fsc")
        }
        assertThat(list.partitions()).containsExactly("modemst1", "modemst2", "fsg", "fsc").inOrder()
        assertThat(list.partitions()).hasSize(4)
        assertThat(reads).isEqualTo(1)

        assertThat(ProfileBackupPartitions { null }.partitions()).isEmpty()

        var attempts = 0
        val flaky = ProfileBackupPartitions {
            attempts++
            if (attempts == 1) throw IllegalStateException("asset closed") else listOf("modemst1")
        }
        assertThat(flaky.partitions()).isEmpty()
        assertThat(flaky.partitions()).containsExactly("modemst1")
    }
}
