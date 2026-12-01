package dev.nightjar.mast.app.wiring.uninstall

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.EnforcementEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UninstallRevertModuleTest {
    private val lines = mutableListOf<Pair<NjLog.Level, String>>()
    private val savedSink = NjLog.sink

    @Before
    fun captureLog() {
        NjLog.sink = NjLog.Sink { level, _, message -> lines += level to message }
    }

    @After
    fun restoreLog() {
        NjLog.sink = savedSink
    }

    @Test
    fun anEmptySuccessMeansTheBridgeKeptTheEntry() {
        checkJournalSync(CommandOutcome.Success(ByteArray(0)))
    }

    @Test
    fun aSuccessWithAPayloadMeansTheBridgeSkippedTheEntry() {
        val error = assertFailsWith<RevertNotKeptException> {
            checkJournalSync(CommandOutcome.Success("oplus_freezer:dev.nightjar.mast\n".encodeToByteArray()))
        }
        assertEquals("target_invalid", error.code)
    }

    @Test
    fun everyOtherOutcomeIsNotKeptWithItsCode() {
        assertEquals(
            "target_invalid",
            assertFailsWith<RevertNotKeptException> {
                checkJournalSync(CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "target_invalid"))
            }.code,
        )
        assertEquals("store_failed", assertFailsWith<RevertNotKeptException> { checkJournalSync(CommandOutcome.Failed("store_failed")) }.code)
        assertEquals("timeout", assertFailsWith<RevertNotKeptException> { checkJournalSync(CommandOutcome.Timeout) }.code)
        assertEquals("unsupported", assertFailsWith<RevertNotKeptException> { checkJournalSync(CommandOutcome.Unsupported) }.code)
    }

    @Test
    fun theMirrorLogsTheTargetAndTheCodeOfARefusedSync() = runBlocking {
        val mirror = ShellRevertMirror { entry ->
            assertEquals(EnforcementEvent.Phase.PHASE_APPLIED, entry.state)
            checkJournalSync(CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "target_invalid"))
        }

        mirror.oemSettingChanging(ShellRevertMirror.oemTarget("oplus_freezer", "dev.nightjar.mast"), "1_2")

        val warning = lines.single { it.first == NjLog.Level.WARN }.second
        assertTrue("oem:oplus_freezer:dev.nightjar.mast" in warning, warning)
        assertTrue("target_invalid" in warning, warning)
    }
}
