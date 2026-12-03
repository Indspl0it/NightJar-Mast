package dev.nightjar.mast.ui.status.vm

import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.RadioGeneration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GuardRulesTest {
    private val fx = StatusFixtures

    private fun row(sim: Int, g2: AllowState, encrypt: Boolean? = null) = AllowedRow(
        sim = dev.nightjar.mast.dal.api.plugin.SimSlot(sim),
        generations = mapOf(RadioGeneration.G2 to g2),
        requireEncryption = encrypt,
    )

    private fun applied() = AppliedRow(featureId = "block-2g", state = AppliedState.APPLIED, sinceMs = 1L, readbackMs = 1L)

    @Test
    fun aFactThatHoldsOnEverySimHasNoSimList() {
        val line = GuardRules.guardOf(
            listOf(applied()),
            AllowedNow(listOf(row(0, AllowState.BLOCKED), row(1, AllowState.BLOCKED))),
        )
        val fact = line.facts.single { it.kind == GuardFactKind.NETWORK_2G_OFF }
        assertTrue(fact.sims.isEmpty())
        assertEquals(1, line.applied)
    }

    @Test
    fun aFactOnOneSimNamesThatSimFromOne() {
        val line = GuardRules.guardOf(
            emptyList(),
            AllowedNow(listOf(row(0, AllowState.ALLOWED), row(1, AllowState.BLOCKED))),
        )
        assertEquals(listOf(2), line.facts.single { it.kind == GuardFactKind.NETWORK_2G_OFF }.sims)
    }

    @Test
    fun nothingBlockedGivesNoFacts() {
        val line = GuardRules.guardOf(emptyList(), AllowedNow(listOf(row(0, AllowState.ALLOWED))))
        assertTrue(line.facts.isEmpty())
        assertEquals(0, line.applied + line.held + line.failed)
    }

    @Test
    fun requiredEncryptionIsAFact() {
        val line = GuardRules.guardOf(emptyList(), AllowedNow(listOf(row(0, AllowState.ALLOWED, encrypt = true))))
        assertEquals(listOf(GuardFactKind.REQUIRE_ENCRYPTION), line.facts.map { it.kind })
    }

    @Test
    fun theFixtureGuardIsWhatTheScreenGoldensUse() {
        assertEquals(2, fx.guard().facts.size)
    }
}
