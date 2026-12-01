package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The re-probe triggers: first run, fingerprint, modem build, app API level and user request. */
class ReprobeTriggersTest {

    private val base = ProbeTriggerState.of("TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys", "TEST.MODEM.1.0", 1)

    @Test
    fun firstRunWhenNoPreviousState() {
        assertThat(ReprobeTriggers.reasons(null, base, userRequest = false)).containsExactly(ReprobeReason.FIRST_RUN)
    }

    @Test
    fun sameStateGivesNoReason() {
        val again = ProbeTriggerState.of("TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys", " TEST.MODEM.1.0 ", 1)
        assertThat(ReprobeTriggers.reasons(base, again, userRequest = false)).isEmpty()
    }

    @Test
    fun eachChangeGivesItsReason() {
        val os = ProbeTriggerState.of("TestMaker/tm1/tm1:16/BUILD.002/1:user/release-keys", "TEST.MODEM.1.0", 1)
        assertThat(ReprobeTriggers.reasons(base, os, false)).containsExactly(ReprobeReason.FINGERPRINT_CHANGED)

        val modem = ProbeTriggerState.of("TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys", "TEST.MODEM.2.0", 1)
        assertThat(ReprobeTriggers.reasons(base, modem, false)).containsExactly(ReprobeReason.EXT_BUILD_ID_CHANGED)

        val app = base.copy(apiLevel = 2)
        assertThat(ReprobeTriggers.reasons(base, app, false)).containsExactly(ReprobeReason.API_LEVEL_CHANGED)

        assertThat(ReprobeTriggers.reasons(base, base, true)).containsExactly(ReprobeReason.USER_REQUEST)
    }

    @Test
    fun severalReasonsComeInEnumOrder() {
        val all = ProbeTriggerState.of("other", "other", 9)
        assertThat(ReprobeTriggers.reasons(base, all, true)).containsExactly(
            ReprobeReason.FINGERPRINT_CHANGED,
            ReprobeReason.EXT_BUILD_ID_CHANGED,
            ReprobeReason.API_LEVEL_CHANGED,
            ReprobeReason.USER_REQUEST,
        ).inOrder()
        assertThat(ReprobeTriggers.reasons(null, all, true))
            .containsExactly(ReprobeReason.FIRST_RUN, ReprobeReason.USER_REQUEST)
            .inOrder()
    }

    @Test
    fun aValueThatCanNoLongerBeReadCountsAsChanged() {
        val lost = base.copy(extBuildIdSha256 = null)
        assertThat(ReprobeTriggers.reasons(base, lost, false)).containsExactly(ReprobeReason.EXT_BUILD_ID_CHANGED)
    }

    @Test
    fun aValueNeverReadDoesNotTriggerEveryStart() {
        val unread = base.copy(fingerprintSha256 = null)
        assertThat(ReprobeTriggers.reasons(unread, unread, false)).isEmpty()
        // Read for the first time: one probe.
        assertThat(ReprobeTriggers.reasons(unread, base, false)).containsExactly(ReprobeReason.FINGERPRINT_CHANGED)
    }

    @Test
    fun stateKeepsDigestsOnlyAndBlankIsUnread() {
        assertThat(base.fingerprintSha256).hasLength(64)
        assertThat(base.fingerprintSha256).doesNotContain("TestMaker")
        assertThat(ProbeTriggerState.of("  ", "", 1)).isEqualTo(ProbeTriggerState(null, null, 1))
    }

    @Test
    fun stateRejectsBadValues() {
        assertThat(runCatching { ProbeTriggerState("abc", null, 1) }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(runCatching { ProbeTriggerState(null, null, -1) }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
