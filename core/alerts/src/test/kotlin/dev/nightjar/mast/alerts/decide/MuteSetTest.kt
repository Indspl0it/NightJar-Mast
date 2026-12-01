package dev.nightjar.mast.alerts.decide

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.decide.TestIncidents.MINUTE
import dev.nightjar.mast.alerts.decide.TestIncidents.SIGNAL
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.alerts.decide.TestIncidents.finding
import dev.nightjar.mast.alerts.decide.TestIncidents.incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Assert.assertThrows
import org.junit.Test

class MuteSetTest {

    private fun mute(signal: String = SIGNAL, sim: SimSlot? = null, from: Long = T0, until: Long? = null) =
        Mute(signal, sim, from, until)

    @Test
    fun noMutesMutesNothing() {
        assertThat(MuteSet.NONE.mutes(incident(), T0)).isFalse()
    }

    @Test
    fun muteIsActiveFromItsStartUntilJustBeforeItsEnd() {
        val m = mute(from = T0, until = T0 + MINUTE)
        assertThat(m.activeAt(T0 - 1)).isFalse()
        assertThat(m.activeAt(T0)).isTrue()
        assertThat(m.activeAt(T0 + MINUTE - 1)).isTrue()
        assertThat(m.activeAt(T0 + MINUTE)).isFalse()
    }

    @Test
    fun signalMuteMustCoverEveryRealFinding() {
        val signals = listOf(finding(signalKey = SIGNAL), finding(signalKey = "other_signal"))
        val inc = incident(signals = signals)
        assertThat(MuteSet(listOf(mute())).mutes(inc, T0)).isFalse()
        assertThat(MuteSet(listOf(mute(), mute(signal = "other_signal"))).mutes(inc, T0)).isTrue()
    }

    @Test
    fun incidentWithNoRealFindingsIsMutedOnlyByType() {
        val inc = incident(signals = emptyList())
        assertThat(MuteSet(listOf(mute())).mutes(inc, T0)).isFalse()
        assertThat(MuteSet(listOf(mute(signal = IncidentType.FORCED_2G.key))).mutes(inc, T0)).isTrue()
    }

    @Test
    fun typeMuteMustCoverEverySimOfTheIncident() {
        val inc = incident(sims = setOf(SIM_1, SIM_2))
        val typeKey = IncidentType.FORCED_2G.key
        val one = MuteSet(listOf(mute(signal = "unrelated", sim = SIM_1), mute(signal = typeKey, sim = SIM_1)))
        assertThat(one.mutes(inc, T0)).isFalse()
        val both = MuteSet(listOf(mute(signal = typeKey, sim = SIM_1), mute(signal = typeKey, sim = SIM_2)))
        assertThat(both.mutes(inc, T0)).isTrue()
    }

    @Test
    fun deviceIncidentNeedsAnAllSimsOrDeviceMute() {
        val inc = incident(sims = setOf(SimSlot.DEVICE))
        val typeKey = IncidentType.FORCED_2G.key
        assertThat(MuteSet(listOf(mute(signal = typeKey, sim = SIM_1))).mutes(inc, T0)).isFalse()
        assertThat(MuteSet(listOf(mute(signal = typeKey, sim = SimSlot.DEVICE))).mutes(inc, T0)).isTrue()
        assertThat(MuteSet(listOf(mute(signal = typeKey))).mutes(inc, T0)).isTrue()
    }

    @Test
    fun badMutesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { mute(signal = " ") }
        assertThrows(IllegalArgumentException::class.java) { mute(from = -1L) }
        assertThrows(IllegalArgumentException::class.java) { mute(from = T0, until = T0 - 1) }
    }
}
