package dev.nightjar.mast.backend.iradio3.policy

import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Hal3RadioPolicyTest {
    private val txn = TxnId(11)
    private val sim0 = SimSlot(0)

    /** What the fake setter does with a write. */
    private enum class WriteMode { STORE, IGNORE, THROW_UNSUPPORTED, THROW_SECURITY, THROW_OTHER }

    /** A fake telephony manager with one value per preference and SIM. */
    private class FakeSurface : Hal3PolicySurface {
        val values = HashMap<Pair<Hal3Preference, SimSlot>, Boolean>()
        val writes = ArrayList<Triple<Hal3Preference, SimSlot, Boolean>>()
        val writeModes = ArrayDeque<WriteMode>()
        val readErrors = HashMap<Hal3Preference, Exception>()

        private fun key(preference: Hal3Preference, sim: SimSlot) =
            preference to if (preference.perSim) sim else SimSlot.DEVICE

        override fun read(preference: Hal3Preference, sim: SimSlot): Boolean {
            readErrors[preference]?.let { throw it }
            return values[key(preference, sim)] ?: error("no value")
        }

        override fun write(preference: Hal3Preference, sim: SimSlot, enabled: Boolean) {
            writes += Triple(preference, sim, enabled)
            when (writeModes.removeFirstOrNull() ?: WriteMode.STORE) {
                WriteMode.STORE -> values[key(preference, sim)] = enabled
                WriteMode.IGNORE -> Unit
                WriteMode.THROW_UNSUPPORTED -> throw UnsupportedOperationException("unsupported by modem")
                WriteMode.THROW_SECURITY -> throw SecurityException("no permission")
                WriteMode.THROW_OTHER -> throw IllegalArgumentException("bad")
            }
        }
    }

    private class Rig(val scope: TestScope) {
        val surface = FakeSurface().apply {
            values[Hal3Preference.NULL_CIPHER_AND_INTEGRITY to SimSlot.DEVICE] = true
            values[Hal3Preference.IDENTIFIER_DISCLOSURE to SimSlot.DEVICE] = false
            values[Hal3Preference.SECURITY_ALGORITHM_REPORTS to SimSlot.DEVICE] = false
            values[Hal3Preference.N1_MODE to SimSlot(0)] = true
        }
        val policy = Hal3RadioPolicy(surface, StandardTestDispatcher(scope.testScheduler))
    }

    private fun test(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    @Test
    fun requiring_encryption_calls_the_setter_and_returns_the_read_back() = test { rig ->
        val result = rig.policy.setNullCipherAllowed(allowed = false, txn = txn)

        assertEquals(ControlResult.Done(byteArrayOf(0)), result)
        val expected = listOf(Triple(Hal3Preference.NULL_CIPHER_AND_INTEGRITY, SimSlot.DEVICE, false))
        assertEquals(expected, rig.surface.writes)
        assertEquals(false, rig.policy.nullCipherAllowed())
    }

    @Test
    fun a_value_that_the_modem_did_not_take_fails_with_the_read_back_and_no_second_write() = test { rig ->
        rig.surface.writeModes += WriteMode.IGNORE

        val result = rig.policy.setN1Mode(sim0, enabled = false, txn = txn)

        val failed = assertIs<ControlResult.Failed>(result)
        assertTrue("written: n1_mode" in failed.error)
        assertTrue("read back: n1_mode=1" in failed.error)
        assertEquals(true, rig.policy.n1Mode(sim0))
        // Only the change: nothing is written back.
        assertEquals(listOf(Triple(Hal3Preference.N1_MODE, sim0, false)), rig.surface.writes)
    }

    @Test
    fun a_change_without_a_transaction_is_refused_before_any_read() = test { rig ->
        rig.surface.readErrors[Hal3Preference.N1_MODE] = IllegalArgumentException("must not be read")

        val result = rig.policy.setN1Mode(sim0, enabled = false, txn = TxnId(0))

        assertEquals(RefuseReason.NO_TXN, assertIs<ControlResult.Refused>(result).reason)
        assertTrue(rig.surface.writes.isEmpty())
    }

    @Test
    fun a_value_already_in_place_is_not_written_again() = test { rig ->
        val result = rig.policy.setNullCipherAllowed(allowed = true, txn = txn)

        assertEquals(ControlResult.Done(byteArrayOf(1)), result)
        assertTrue(rig.surface.writes.isEmpty())
    }

    @Test
    fun a_getter_that_throws_maps_to_a_result_and_changes_nothing() = test { rig ->
        val cases = listOf(
            UnsupportedOperationException("unsupported by modem") to ControlResult.Unsupported,
            NoSuchMethodException("isN1ModeEnabled") to ControlResult.Unsupported,
        )
        cases.forEach { (error, expected) ->
            rig.surface.readErrors[Hal3Preference.N1_MODE] = error
            assertEquals(expected, rig.policy.setN1Mode(sim0, enabled = false, txn = txn))
        }
        rig.surface.readErrors[Hal3Preference.N1_MODE] = SecurityException("no permission")
        val security = rig.policy.setN1Mode(sim0, enabled = false, txn = txn)
        assertEquals(RefuseReason.NOT_AVAILABLE, assertIs<ControlResult.Refused>(security).reason)
        rig.surface.readErrors[Hal3Preference.N1_MODE] = IllegalStateException("no subscription")
        val noSim = rig.policy.setN1Mode(sim0, enabled = false, txn = txn)
        assertEquals(RefuseReason.NOT_AVAILABLE, assertIs<ControlResult.Refused>(noSim).reason)
        assertNull(rig.policy.n1Mode(sim0))
        assertTrue(rig.surface.writes.isEmpty())
    }

    @Test
    fun a_setter_that_throws_changes_nothing() = test { rig ->
        rig.surface.writeModes += WriteMode.THROW_UNSUPPORTED
        assertEquals(ControlResult.Unsupported, rig.policy.setN1Mode(sim0, enabled = false, txn = txn))

        rig.surface.writeModes += WriteMode.THROW_SECURITY
        val security = rig.policy.setN1Mode(sim0, enabled = false, txn = txn)
        assertEquals(RefuseReason.NOT_AVAILABLE, assertIs<ControlResult.Refused>(security).reason)

        rig.surface.writeModes += WriteMode.THROW_OTHER
        val other = assertIs<ControlResult.Failed>(rig.policy.setN1Mode(sim0, enabled = false, txn = txn))
        assertTrue("IllegalArgumentException" in other.error)
        assertTrue("bad" !in other.error)
    }

    @Test
    fun the_transparency_reports_change_together_and_a_partial_failure_is_reported_as_written() = test { rig ->
        val bothOn = TransparencyState(identifierDisclosure = true, securityAlgorithms = true)
        val done = rig.policy.setTransparency(identifierDisclosure = true, securityAlgorithms = true, txn = txn)
        assertEquals(ControlResult.Done(byteArrayOf(1, 1)), done)
        assertEquals(bothOn, rig.policy.transparency())
        rig.surface.writes.clear()

        // The first setter works, the second throws: the result names what was written and read
        // back, and the first value is not written back.
        rig.surface.writeModes += listOf(WriteMode.STORE, WriteMode.THROW_OTHER)
        val failed = rig.policy.setTransparency(identifierDisclosure = false, securityAlgorithms = false, txn = txn)
        val error = assertIs<ControlResult.Failed>(failed).error
        assertTrue("a setter failed" in error)
        assertTrue("written: identifier_disclosure;" in error)
        assertTrue("identifier_disclosure=0" in error)
        assertTrue("security_algorithm_reports=1" in error)
        assertEquals(2, rig.surface.writes.size)
        assertEquals(TransparencyState(identifierDisclosure = false, securityAlgorithms = true), rig.policy.transparency())
    }

    @Test
    fun an_unreadable_transparency_report_reads_as_null() = test { rig ->
        rig.surface.readErrors[Hal3Preference.IDENTIFIER_DISCLOSURE] =
            UnsupportedOperationException("unsupported by modem")

        val expected = TransparencyState(identifierDisclosure = null, securityAlgorithms = false)
        assertEquals(expected, rig.policy.transparency())
    }

    @Test
    fun the_n1_mode_of_each_sim_is_separate() = test { rig ->
        val sim1 = SimSlot(1)
        rig.surface.values[Hal3Preference.N1_MODE to sim1] = true

        assertIs<ControlResult.Done>(rig.policy.setN1Mode(sim1, enabled = false, txn = txn))

        assertEquals(true, rig.policy.n1Mode(sim0))
        assertEquals(false, rig.policy.n1Mode(sim1))
    }
}
