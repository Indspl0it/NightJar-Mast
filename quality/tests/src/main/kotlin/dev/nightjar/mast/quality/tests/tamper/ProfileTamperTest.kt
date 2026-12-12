package dev.nightjar.mast.quality.tests.tamper

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.levels.LabDeviceOnly
import dev.nightjar.mast.quality.tests.failure.radio.RawBridgeClient
import dev.nightjar.mast.quality.tests.labgate.LabDeviceRule
import dev.nightjar.mast.quality.tests.writegate.BridgeTestClient
import dev.nightjar.mast.quality.tests.writegate.LabSetup
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult.Status
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

/**
 * Refused device profiles at the bridge, on a lab device.
 *
 * The test sends a `Configure` with an empty profile and with a profile over the size limit. The
 * bridge must refuse both. Each case uses a new connection, so one refusal cannot hide the next.
 *
 * With an empty profile store, the bridge then runs with no modem allow-list: a write to the lab
 * scratch file must be refused on the allow-list, and a read before and after must give the same
 * answer. The write also carries a previous value that the file can never hold, so it can never
 * write.
 *
 * Lab setup: the lab-device rule gates the test, and [LabSetup] checks the lab arguments. The lab
 * runner starts the bridge with `NJ_APP_UID` set to this test package. For the write check it
 * also starts the bridge with an empty profile store and passes
 * `-e nightjarBridgeProfileStore empty`.
 */
@LabDeviceOnly
@RunWith(AndroidJUnit4::class)
class ProfileTamperTest {

    @get:Rule(order = Int.MIN_VALUE)
    val labGate = LabDeviceRule()

    private lateinit var setup: LabSetup

    @Before
    fun loadSetup() {
        setup = LabSetup.load()
        check(setup.profileBytes.size > 2) { "The lab profile is too short." }
    }

    @Test
    fun everyRefusedProfileIsRefused() {
        val cases = listOf(
            Refused("empty profile", ByteArray(0)),
            Refused("profile one byte over the size limit", ByteArray(MAX_PROFILE_BYTES + 1) { ' '.code.toByte() }),
        )
        val missed = mutableListOf<String>()
        for (case in cases) {
            val refusal = RawBridgeClient.connect().use { bridge ->
                bridge.hello(setup.schemaMinor)
                bridge.configure(case.profile, setup.qdbSha256, setup.certPin)
            }
            if (refusal == null || refusal.status !in CONFIGURE_REFUSALS) {
                missed += "${case.name}: ${refusal?.status ?: "no refusal"}"
            }
        }
        assertTrue("The bridge accepted refused profiles:\n" + missed.joinToString("\n"), missed.isEmpty())
    }

    @Test
    fun afterARefusedProfileTheBridgeHasNoAllowList() {
        val store = InstrumentationRegistry.getArguments().getString(ARG_PROFILE_STORE)
        assumeTrue("The bridge must start with an empty profile store (-e $ARG_PROFILE_STORE empty).", store == "empty")
        RawBridgeClient.connect().use { bridge ->
            bridge.hello(setup.schemaMinor)
            val refusal = bridge.configure(ByteArray(0), setup.qdbSha256, setup.certPin)
            assertTrue("The bridge did not refuse an empty profile.", refusal?.status in CONFIGURE_REFUSALS)

            val txn = newTxnId()
            try {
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
                    "Without a valid profile the bridge must refuse the write on the allow-list.",
                    Status.STATUS_REFUSED_ALLOWLIST,
                    result.status,
                )
                assertEquals("The read-back of the scratch file changed.", before, bridge.readEfs(setup.scratchEfsPath))
            } finally {
                runCatching { bridge.syncJournal(null, setup.scratchEfsPath) }
            }
        }
    }

    private class Refused(val name: String, val profile: ByteArray)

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

        /** The bridge limit for one profile: 1 MiB. */
        const val MAX_PROFILE_BYTES = 1024 * 1024
        val CONFIGURE_REFUSALS = setOf(CommandResult.Status.STATUS_REFUSED, CommandResult.Status.STATUS_ERROR)
        val SCRATCH_VALUE = "nightjar-tamper-test".encodeUtf8()
        val IMPOSSIBLE_PREV = "nightjar-impossible-previous-value-7f3a".encodeUtf8()
    }
}
