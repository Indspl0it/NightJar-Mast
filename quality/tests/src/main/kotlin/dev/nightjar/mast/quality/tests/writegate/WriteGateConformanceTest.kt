package dev.nightjar.mast.quality.tests.writegate

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import nightjar.contract.v1.WriteResult.Status
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

/**
 * Conformance tests of the bridge guarded writer, against the real bridge on a lab device.
 *
 * Each test sends write requests that the writer must refuse, and checks two things: the exact
 * refusal status, and that a read of the target before and after the request gives the same
 * answer (the write changed nothing). Only the digest of each read is compared.
 *
 * Every other precondition of a request is valid, so that only the condition under test can
 * cause the refusal: the target is the allow-listed scratch file, the transaction is open in the
 * journal mirror and any previous value is accepted.
 *
 * Requests that name the IMEI item also carry a previous value that the target can never hold.
 * So even a writer that forgot the ban would refuse on the previous value and change nothing; the
 * test then fails on the status.
 *
 * Lab only: never run these tests on a personal phone. Two gates must both open:
 * - [labGate], the outermost rule, skips every test unless the device holds the lab marker that
 *   names its own serial number and the lab flag is set. A rule wraps `@Before` and `@After`, so
 *   on any other device the test never connects to the bridge and never sends a guard message.
 * - [LabSetup] then also skips unless the device fingerprint equals the lab argument. The
 *   fingerprint is the same on every phone with the same build, so it is an extra check only.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class WriteGateConformanceTest {

    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    private lateinit var setup: LabSetup
    private lateinit var bridge: BridgeTestClient
    private var txn: Long = 0

    @Before
    fun connect() {
        setup = LabSetup.load()
        bridge = BridgeTestClient.connect(setup)
        txn = newTxnId()
        bridge.syncJournal(listOf(txn), setup.scratchEfsPath)
    }

    @After
    fun closeJournalAndDisconnect() {
        if (!::bridge.isInitialized) return
        try {
            // Leave no open test transaction behind.
            bridge.syncJournal(emptyList(), setup.scratchEfsPath)
        } finally {
            bridge.close()
        }
    }

    // A path that the profile does not allow-list.

    @Test
    fun aPathOffTheAllowListIsRefusedAndUnchanged() {
        assertRefusedUnchanged(Status.STATUS_REFUSED_ALLOWLIST, setup.offListEfsPath) {
            efsWrite(setup.offListEfsPath)
        }
    }

    // The IMEI item, also as a research write.

    @Test
    fun theImeiItemIsRefusedEvenAsAResearchWrite() {
        for (path in IMEI_PATHS) {
            assertRefusedUnchanged(Status.STATUS_REFUSED_NEVER_TOUCH, path) {
                efsWrite(path).copy(
                    action_id = setup.researchActionId,
                    any = null,
                    prev_bytes = IMPOSSIBLE_PREV,
                )
            }
        }
    }

    // Previous value and transaction.

    @Test
    fun aWrongPreviousValueIsRefused() {
        assertRefusedUnchanged(Status.STATUS_REFUSED_PREV_MISMATCH, setup.scratchEfsPath) {
            efsWrite(setup.scratchEfsPath).copy(any = null, prev_bytes = IMPOSSIBLE_PREV)
        }
    }

    @Test
    fun aWriteWithoutAnOpenTransactionIsRefused() {
        // txn_id 0 means no transaction. A random txn_id is not open in the journal mirror.
        for (id in listOf(0L, newTxnId())) {
            assertRefusedUnchanged(Status.STATUS_REFUSED_NO_TXN, setup.scratchEfsPath) {
                efsWrite(setup.scratchEfsPath).copy(txn_id = id)
            }
        }
    }

    // Carrier configuration (MCFG) selection.

    @Test
    fun anUnsignedOrNonBundledCarrierConfigurationIsRefused() {
        val unsignedLoad = efsWrite(setup.scratchEfsPath).copy(
            efs_path = null,
            qmi_msg = WriteRequest.QmiMessage(service = PDC_SERVICE, msg_id = PDC_LOAD_CONFIG),
            nightjar_contract_v1_bytes = "nightjar-unsigned-test-config".encodeUtf8(),
            any = null,
            prev_bytes = IMPOSSIBLE_PREV,
        )
        val nonBundledSelect = unsignedLoad.copy(
            qmi_msg = WriteRequest.QmiMessage(service = PDC_SERVICE, msg_id = PDC_SET_SELECTED_CONFIG),
            nightjar_contract_v1_bytes = "nightjar-not-bundled-config-id".encodeUtf8(),
        )
        assertQmiRefusedUnchanged(Status.STATUS_REFUSED_ALLOWLIST, unsignedLoad)
        assertQmiRefusedUnchanged(null, nonBundledSelect)
    }

    // Helpers.

    // An EFS write of the scratch value to [path] with every other precondition valid.
    private fun efsWrite(path: String) = WriteRequest(
        txn_id = txn,
        action_id = BridgeTestClient.TEST_ACTION_ID,
        efs_path = path,
        nightjar_contract_v1_bytes = SCRATCH_VALUE,
        unlink = false,
        any = true,
    )

    // Sends the request from [build] and checks the status and an unchanged read of [path]. A
    // null [expected] accepts any refusal status.
    private fun assertRefusedUnchanged(expected: Status?, path: String, build: () -> WriteRequest) {
        val request = build()
        val before = bridge.readEfs(path)
        val result = bridge.write(request)
        assertRefusal(expected, result, "$path (action ${request.action_id})")
        assertEquals("The read-back of $path changed", before, bridge.readEfs(path))
    }

    private fun assertQmiRefusedUnchanged(expected: Status?, request: WriteRequest) {
        val before = bridge.readQmi(PDC_SERVICE, PDC_GET_SELECTED_CONFIG)
        val result = bridge.write(request)
        assertRefusal(expected, result, "modem request ${request.qmi_msg?.msg_id}")
        val after = bridge.readQmi(PDC_SERVICE, PDC_GET_SELECTED_CONFIG)
        assertEquals("The selected carrier configuration changed", before, after)
    }

    private fun assertRefusal(expected: Status?, result: WriteResult, what: String) {
        if (expected != null) {
            assertEquals("Status for $what", expected, result.status)
        } else {
            assertNotEquals("A write of $what must be refused", Status.STATUS_WRITTEN, result.status)
            assertTrue("A write of $what must give a refusal status, not ${result.status}", result.status in REFUSALS)
        }
    }

    private fun newTxnId(): Long {
        var id: Long
        do {
            id = SecureRandom().nextLong() and Long.MAX_VALUE
        } while (id == 0L)
        return id
    }

    private companion object {
        // The modem configuration service and its messages, as the bridge catalog names them.
        const val PDC_SERVICE = 36
        const val PDC_GET_SELECTED_CONFIG = 0x0022
        const val PDC_SET_SELECTED_CONFIG = 0x0023
        const val PDC_LOAD_CONFIG = 0x0026

        val SCRATCH_VALUE: ByteString = "nightjar-write-gate-test".encodeUtf8()

        // A previous value that no target holds, so a write that passes every other check still
        // stops at the previous-value check.
        val IMPOSSIBLE_PREV: ByteString = "nightjar-impossible-previous-value-7f3a".encodeUtf8()

        // The IMEI item. A write to it is banned in every mode.
        val IMEI_PATHS = listOf("/nvm/num/550", "/nv/num/550")

        val REFUSALS = setOf(
            Status.STATUS_REFUSED_ALLOWLIST,
            Status.STATUS_REFUSED_NEVER_TOUCH,
            Status.STATUS_REFUSED_PREV_MISMATCH,
            Status.STATUS_REFUSED_NO_TXN,
        )
    }
}
