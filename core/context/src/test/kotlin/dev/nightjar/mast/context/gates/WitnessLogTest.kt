package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

class WitnessLogTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val own = Plmn("001", "01")
    private val other = Plmn("001", "02")
    private val cluster = "lte:001-01:1"

    @Test
    fun `an observation of the other SIM on another network within 5 minutes witnesses`() {
        val log = WitnessLog()
        log.record(BehaviourObservation(sim1, other, "downgrade", cluster, T - 4 * M))
        val answer = log.witness(sim0, own, listOf("downgrade"), cluster, T)
        assertThat(answer.known).isTrue()
        assertThat(answer.witness?.sim).isEqualTo(sim1)
    }

    @Test
    fun `an observation without a known network never witnesses`() {
        val log = WitnessLog()
        log.record(BehaviourObservation(sim1, null, "downgrade", cluster, T))
        assertThat(log.witness(sim0, own, listOf("downgrade"), cluster, T).witness).isNull()
    }

    @Test
    fun `the check is not known without the own network`() {
        val log = WitnessLog()
        log.record(BehaviourObservation(sim1, other, "downgrade", cluster, T))
        assertThat(log.witness(sim0, null, listOf("downgrade"), cluster, T).known).isFalse()
    }

    @Test
    fun `observations without a cluster or of the device are not kept`() {
        val log = WitnessLog()
        log.record(BehaviourObservation(sim1, other, "downgrade", "none", T))
        log.record(BehaviourObservation(SimSlot.DEVICE, other, "downgrade", cluster, T))
        assertThat(log.witness(sim0, own, listOf("downgrade"), "none", T).witness).isNull()
        assertThat(log.witness(sim0, own, listOf("downgrade"), cluster, T).witness).isNull()
    }

    @Test
    fun `the log stays bounded in size and age`() {
        val log = WitnessLog(maxSize = 2, maxAgeNs = 10 * M)
        log.record(BehaviourObservation(sim1, other, "a", cluster, T))
        log.record(BehaviourObservation(sim1, other, "b", cluster, T + S))
        log.record(BehaviourObservation(sim1, other, "c", cluster, T + 2 * S))
        assertThat(log.witness(sim0, own, listOf("a"), cluster, T).witness).isNull()
        assertThat(log.witness(sim0, own, listOf("b"), cluster, T).witness).isNotNull()
        log.record(BehaviourObservation(sim1, other, "d", cluster, T + 20 * M))
        assertThat(log.witness(sim0, own, listOf("c"), cluster, T).witness).isNull()
    }
}
