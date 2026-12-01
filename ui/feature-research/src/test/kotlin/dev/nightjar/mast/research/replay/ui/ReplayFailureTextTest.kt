package dev.nightjar.mast.research.replay.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.research.R
import org.junit.Test

class ReplayFailureTextTest {

    @Test
    fun aKnownCodeGetsItsOwnSentence() {
        assertThat(ReplayFailureText.of("offline_decode_not_in_bridge", true)).isEqualTo(R.string.research_replay_failed_no_decode)
        assertThat(ReplayFailureText.of("format_not_supported", true)).isEqualTo(R.string.research_replay_failed_format)
        assertThat(ReplayFailureText.of("version_not_runnable downgrade 3", false)).isEqualTo(R.string.research_replay_failed_not_runnable)
        assertThat(ReplayFailureText.of("downgrade 3: analyzer_not_loaded", false)).isEqualTo(R.string.research_replay_failed_not_loaded)
    }

    @Test
    fun anUnknownReasonGetsTheGeneralSentenceOfItsKind() {
        assertThat(ReplayFailureText.of("IllegalStateException", false)).isEqualTo(R.string.research_replay_failed)
        assertThat(ReplayFailureText.of("decode_failed", true)).isEqualTo(R.string.research_replay_failed_decode)
        assertThat(ReplayFailureText.of("", false)).isEqualTo(R.string.research_replay_failed)
    }
}
