package dev.nightjar.mast.research.unlock

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UnlockRulesTest {
    private val good = UnlockInputs(researchMode = true)

    private fun status(inputs: UnlockInputs, check: UnlockCheck): CheckStatus =
        UnlockRules.evaluate(inputs).single { it.check == check }.status

    @Test
    fun researchModeIsTheOnlyCondition() {
        assertThat(UnlockRules.canWrite(UnlockRules.evaluate(good))).isTrue()
        assertThat(UnlockRules.evaluate(good).map { it.check })
            .containsExactly(UnlockCheck.RESEARCH_MODE)
    }

    @Test
    fun researchModeOffOrUnknownBlocks() {
        assertThat(status(good.copy(researchMode = false), UnlockCheck.RESEARCH_MODE)).isEqualTo(CheckStatus.NOT_MET)
        assertThat(status(good.copy(researchMode = null), UnlockCheck.RESEARCH_MODE)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(UnlockRules.canWrite(UnlockRules.evaluate(good.copy(researchMode = false)))).isFalse()
        assertThat(UnlockRules.canWrite(UnlockRules.evaluate(good.copy(researchMode = null)))).isFalse()
    }

    @Test
    fun noResultsNeverAllowsAWrite() {
        assertThat(UnlockRules.canWrite(emptyList())).isFalse()
    }
}
