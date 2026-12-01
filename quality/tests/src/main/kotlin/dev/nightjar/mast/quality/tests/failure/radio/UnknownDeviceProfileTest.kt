package dev.nightjar.mast.quality.tests.failure.radio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import dev.nightjar.mast.quality.tests.writegate.BridgeTestClient
import dev.nightjar.mast.quality.tests.writegate.LabSetup
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult.Status
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

/**
 * An unknown device: no signed profile matches it, so the bridge keeps the generic profile and
 * refuses every modem write.
 *
 * Through the bridge socket, on a lab device:
 * 1. The test sends a profile whose signature does not verify (the profile of an unknown device
 *    that nobody signed). The bridge must refuse it.
 * 2. The test then asks for a write to the lab scratch file, with every other precondition valid.
 *    The generic profile allow-lists nothing, so the bridge must refuse it on the allow-list, and
 *    a read of the file before and after must give the same answer.
 *
 * The write request also carries a previous value that the file can never hold. So even a bridge
 * that forgot the allow-list stops at the previous-value check and changes nothing; the test then
 * fails on the status.
 *
 * Lab setup: the lab-device rule gates the test. The lab runner starts the bridge with
 * `NJ_APP_UID` set to this test package and with an empty profile store, and passes
 * `-e nightjarBridgeProfileStore empty`. Without that argument the bridge can hold a stored lab
 * profile, so the test is skipped.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class UnknownDeviceProfileTest {

    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    private lateinit var setup: LabSetup
    private lateinit var bridge: RawBridgeClient

    @Before
    fun connect() {
        val store = InstrumentationRegistry.getArguments().getString(ARG_PROFILE_STORE)
        assumeTrue("The bridge must start with an empty profile store (-e $ARG_PROFILE_STORE empty).", store == "empty")
        setup = LabSetup.load()
        bridge = RawBridgeClient.connect()
        bridge.hello(setup.schemaMinor)
    }

    @After
    fun disconnect() {
        if (!::bridge.isInitialized) return
        try {
            runCatching { bridge.syncJournal(null, setup.scratchEfsPath) }
        } finally {
            bridge.close()
        }
    }

    @Test
    fun anUnsignedProfileIsRefusedAndTheGenericProfileRefusesEveryWrite() {
        check(setup.profileSig.isNotEmpty()) { "The lab profile signature is empty." }
        val badSignature = setup.profileSig.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        val refusal = bridge.configure(setup.profileBytes, badSignature, setup.qdbSha256, setup.certPin)
        assertNotNull("The bridge did not refuse a profile with a bad signature.", refusal)
        assertEquals(
            "A refused profile must give a refusal status, not ${refusal?.status}.",
            true,
            refusal?.status in CONFIGURE_REFUSALS,
        )

        val txn = newTxnId()
        bridge.syncJournal(txn, setup.scratchEfsPath)
        val request = WriteRequest(
            txn_id = txn,
            action_id = BridgeTestClient.TEST_ACTION_ID,
            efs_path = setup.scratchEfsPath,
            nightjar_contract_v1_bytes = SCRATCH_VALUE,
            unlink = false,
            any = false,
            prev_bytes = IMPOSSIBLE_PREV,
        )
        val before = bridge.readEfs(setup.scratchEfsPath)
        val result = bridge.write(request)
        assertEquals(
            "The generic profile must refuse the write on the allow-list.",
            Status.STATUS_REFUSED_ALLOWLIST,
            result.status,
        )
        assertEquals("The read-back of the scratch file changed.", before, bridge.readEfs(setup.scratchEfsPath))
    }

    private fun newTxnId(): Long {
        val random = SecureRandom()
        var id: Long
        do {
            id = random.nextLong() and Long.MAX_VALUE
        } while (id == 0L)
        return id
    }

    private companion object {
        const val ARG_PROFILE_STORE = "nightjarBridgeProfileStore"
        val CONFIGURE_REFUSALS = setOf(CommandResult.Status.STATUS_REFUSED, CommandResult.Status.STATUS_ERROR)
        val SCRATCH_VALUE = "nightjar-unknown-device-test".encodeUtf8()
        val IMPOSSIBLE_PREV = "nightjar-impossible-previous-value-7f3a".encodeUtf8()
    }
}
