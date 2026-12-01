package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.R
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class HookOutcomeNoticeTest {
    private fun event(type: String, vararg fields: Pair<String, String>) =
        NormalizedEvent(generic_event = GenericEvent(type = type, fields = linkedMapOf(*fields)))

    @Test
    fun onlyAReportWithNotifyUserTrueGivesANote() {
        assertThat(HookOutcomeNote.of(event("esim_operation", "outcome" to "denied", "notify_user" to "false"))).isNull()
        assertThat(HookOutcomeNote.of(event("esim_operation", "outcome" to "denied"))).isNull()
        assertThat(HookOutcomeNote.of(event("hook_manifest", "notify_user" to "true"))).isNull()
        assertThat(HookOutcomeNote.of(NormalizedEvent())).isNull()
        assertThat(HookOutcomeNote.of(event("esim_operation", "outcome" to "timed_out_dropped", "notify_user" to "true")))
            .isEqualTo(HookOutcomeNote(HookOutcomeKind.ESIM, HookOutcomeClass.STOPPED))
    }

    @Test
    fun aReportOfARemovedHookGivesNoNote() {
        assertThat(HookOutcomeNote.of(event("mmi_guard", "outcome" to "blocked", "notify_user" to "true"))).isNull()
        assertThat(HookOutcomeNote.of(event("stk_policy", "outcome" to "blocked", "notify_user" to "true"))).isNull()
        assertThat(HookOutcomeNote.of(event("ims_gate", "outcome" to "rejected", "notify_user" to "true"))).isNull()
    }

    @Test
    fun theOutcomeWordsMapToAClass() {
        assertThat(HookOutcomeNote.classOf("refused_unreachable")).isEqualTo(HookOutcomeClass.REFUSED_UNREACHABLE)
        for (stopped in listOf("denied", "timed_out_dropped")) {
            assertThat(HookOutcomeNote.classOf(stopped)).isEqualTo(HookOutcomeClass.STOPPED)
        }
        for (failed in listOf("rejected_not_sent", "allowed_not_run", "something_new")) {
            assertThat(HookOutcomeNote.classOf(failed)).isEqualTo(HookOutcomeClass.NOT_COMPLETED)
        }
    }

    @Test
    fun everyKindAndClassHasItsOwnWordsAndOneNoticeId() {
        val ids = HashSet<Int>()
        for (kind in HookOutcomeKind.entries) {
            for (outcome in HookOutcomeClass.entries) {
                val note = HookOutcomeNote(kind, outcome)
                val wording = HookOutcomeWording.of(note)
                assertThat(wording.titleRes).isNotEqualTo(0)
                assertThat(wording.bodyRes).isNotEqualTo(0)
                assertThat(ids.add(AndroidHookOutcomePoster.idOf(note))).isTrue()
            }
        }
    }

    @Test
    fun theEsimChangeRefusedForAnUnreachableAppHasItsOwnNotice() {
        val note = HookOutcomeNote.of(event("esim_operation", "outcome" to "refused_unreachable", "notify_user" to "true"))
        assertThat(note).isEqualTo(HookOutcomeNote(HookOutcomeKind.ESIM, HookOutcomeClass.REFUSED_UNREACHABLE))
        val wording = HookOutcomeWording.of(note!!)
        assertThat(wording.titleRes).isEqualTo(R.string.hook_notice_esim_refused_title)
        assertThat(wording.bodyRes).isEqualTo(R.string.hook_notice_esim_refused_body)
    }
}
