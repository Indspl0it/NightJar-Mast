package dev.nightjar.mast.core.api.model.tower

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStateStore
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.read.TrustReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Test

class TowerStateRulesTest {

    private val cell = "lte:001-01:10:1"

    private fun evidence(strong: Int = 0, medium: Int = 0, weak: Int = 0) = TowerEvidence(strong, medium, weak)

    @Test
    fun twoStrongSignalsMakeUntrusted() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(strong = 2))).isEqualTo(TowerState.UNTRUSTED)
    }

    @Test
    fun strongAndMediumMakeUntrusted() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(strong = 1, medium = 1))).isEqualTo(TowerState.UNTRUSTED)
    }

    @Test
    fun strongAndTwoWeakMakeUntrusted() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(strong = 1, weak = 2))).isEqualTo(TowerState.UNTRUSTED)
    }

    @Test
    fun oneStrongSignalMakesSuspect() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(strong = 1))).isEqualTo(TowerState.SUSPECT)
        assertThat(TowerStateRules.stateOfEvidence(evidence(strong = 1, weak = 1))).isEqualTo(TowerState.SUSPECT)
    }

    @Test
    fun twoMediumSignalsMakeSuspect() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(medium = 2))).isEqualTo(TowerState.SUSPECT)
    }

    @Test
    fun mediumAndWeakMakeSuspect() {
        assertThat(TowerStateRules.stateOfEvidence(evidence(medium = 1, weak = 1))).isEqualTo(TowerState.SUSPECT)
    }

    @Test
    fun lessEvidenceGivesNoState() {
        assertThat(TowerStateRules.stateOfEvidence(evidence())).isNull()
        assertThat(TowerStateRules.stateOfEvidence(evidence(medium = 1))).isNull()
        assertThat(TowerStateRules.stateOfEvidence(evidence(weak = 5))).isNull()
    }

    @Test
    fun corroborationSignalsDoNotCount() {
        val counted = TowerEvidence.of(listOf(SignalClass.CORROBORATION, SignalClass.CORROBORATION, SignalClass.STRONG))
        assertThat(counted).isEqualTo(evidence(strong = 1))
    }

    @Test
    fun anUnseenTowerHasNoState() {
        assertThat(TowerStateRules.resolve(null, false, evidence(), seenDays = 0, seen = false)).isNull()
    }

    @Test
    fun aTowerOnFewerThanThreeDaysIsNew() {
        for (days in 0..2) {
            val result = TowerStateRules.resolve(null, false, evidence(), seenDays = days, seen = true)
            assertThat(result?.state).isEqualTo(TowerState.NEW)
            assertThat(result?.reason).isEqualTo(TrustReason.NEW_CELL)
            assertThat(result?.setBy).isEqualTo(TowerStateSetter.APP)
        }
    }

    @Test
    fun aTowerOnThreeDaysIsKnown() {
        val result = TowerStateRules.resolve(null, false, evidence(), seenDays = 3, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.KNOWN)
        assertThat(result?.reason).isEqualTo(TrustReason.FAMILIAR)
    }

    @Test
    fun aKnownTowerWithStrongEvidenceBecomesSuspect() {
        val result = TowerStateRules.resolve(null, false, evidence(strong = 1), seenDays = 30, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.SUSPECT)
        assertThat(result?.reason).isEqualTo(TrustReason.SUSPECT_EVIDENCE)
    }

    @Test
    fun evidenceUntrustedBeatsFamiliarity() {
        val result = TowerStateRules.resolve(null, false, evidence(strong = 2), seenDays = 30, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(result?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun theStoredAppMarkStaysWhenTheEvidenceIsGone() {
        val result = TowerStateRules.resolve(null, true, evidence(), seenDays = 30, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(result?.reason).isEqualTo(TrustReason.APP_UNTRUSTED)
    }

    @Test
    fun theUserTrustedMarkWinsOverEvidenceAndOverTheAppMark() {
        val result = TowerStateRules.resolve(UserTowerMark.TRUSTED, true, evidence(strong = 3), seenDays = 0, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.KNOWN)
        assertThat(result?.setBy).isEqualTo(TowerStateSetter.USER)
        assertThat(result?.reason).isEqualTo(TrustReason.USER_TRUSTED)
    }

    @Test
    fun theUserUntrustedMarkWinsOverFamiliarity() {
        val result = TowerStateRules.resolve(UserTowerMark.UNTRUSTED, false, evidence(), seenDays = 90, seen = true)
        assertThat(result?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(result?.setBy).isEqualTo(TowerStateSetter.USER)
    }

    @Test
    fun aUserMarkCountsEvenWhenThePhoneNeverSawTheTower() {
        val result = TowerStateRules.resolve(UserTowerMark.UNTRUSTED, false, evidence(), seenDays = 0, seen = false)
        assertThat(result?.state).isEqualTo(TowerState.UNTRUSTED)
    }

    @Test
    fun storedKeysRoundTrip() {
        for (state in TowerState.entries) assertThat(TowerState.fromKey(state.key)).isEqualTo(state)
        for (setter in TowerStateSetter.entries) assertThat(TowerStateSetter.fromKey(setter.key)).isEqualTo(setter)
        assertThat(TowerState.fromKey("other")).isNull()
        assertThat(TowerStateSetter.fromKey("")).isNull()
    }

    @Test
    fun aMarkNeedsAValidCellKeyAndTime() {
        assertThrows(IllegalArgumentException::class.java) {
            TowerStateMark("nope", TowerState.UNTRUSTED, TowerStateSetter.APP, null, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TowerStateMark(cell, TowerState.UNTRUSTED, TowerStateSetter.APP, null, -1L)
        }
    }

    @Test
    fun anEvidenceCountCannotBeNegative() {
        assertThrows(IllegalArgumentException::class.java) { TowerEvidence(strong = -1) }
    }

    @Test
    fun theFakeStoreKeepsTheFirstMarkAndOnlyTheUserRemovesIt() = runBlocking {
        val store = FakeTowerStateStore()
        val first = AreaKey.gps(42.605, -5.603)
        assertThat(store.markUntrustedByApp(cell, first, 100L)).isTrue()
        assertThat(store.markUntrustedByApp(cell, AreaKey.tower("001-01", 7L), 200L)).isFalse()
        val kept = store.mark(cell)
        assertThat(kept?.areaKey).isEqualTo(first)
        assertThat(kept?.setAtMs).isEqualTo(100L)
        assertThat(store.remove(cell)).isTrue()
        assertThat(store.remove(cell)).isFalse()
        assertThat(store.mark(cell)).isNull()
    }
}
