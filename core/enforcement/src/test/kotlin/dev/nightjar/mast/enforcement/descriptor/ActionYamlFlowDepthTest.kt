package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The flow nesting scan that runs before the YAML library. */
class ActionYamlFlowDepthTest {

    @Test
    fun nestingAtTheLimitPassesAndOneMoreIsFound() {
        val max = ActionYamlFlowDepth.MAX_DEPTH
        assertThat(ActionYamlFlowDepth.scan("a: " + "[".repeat(max) + "]".repeat(max)).maxDepth).isEqualTo(max)
        val over = ActionYamlFlowDepth.scan("a: 1\nb: " + "{x: ".repeat(max + 1) + "1" + "}".repeat(max + 1))
        assertThat(over.maxDepth).isEqualTo(max + 1)
        assertThat(over.lineOfMax).isEqualTo(2)
    }

    @Test
    fun quotesAndCommentsAreSkippedButApostrophesInWordsAreNot() {
        assertThat(ActionYamlFlowDepth.scan("a: \"[[[{{\"\nb: '[[[ it''s [[['\n").maxDepth).isEqualTo(0)
        assertThat(ActionYamlFlowDepth.scan("a: 1 # [[[[\n").maxDepth).isEqualTo(0)
        assertThat(ActionYamlFlowDepth.scan("a: don't [[x]]").maxDepth).isEqualTo(2)
    }

    @Test
    fun anUnclosedQuoteEndsTheScan() {
        assertThat(ActionYamlFlowDepth.scan("a: \"[[[").maxDepth).isEqualTo(0)
        assertThat(ActionYamlFlowDepth.scan("").lineOfMax).isEqualTo(0)
    }
}
