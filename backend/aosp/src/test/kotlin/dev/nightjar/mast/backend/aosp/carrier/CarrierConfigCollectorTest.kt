package dev.nightjar.mast.backend.aosp.carrier

import dev.nightjar.mast.backend.aosp.nfw.HookFreeAccess
import dev.nightjar.mast.backend.aosp.telephony.testStamper
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.Source
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Synthetic carrier configurations only: made-up values, test carrier IDs 1 and 2.

class CarrierConfigCollectorTest {
    private fun update(slot: Int = 0, carrier: Int? = 1, sub: Int? = 11, values: Map<String, Any?>) =
        CarrierConfigUpdate(slot = slot, subscriptionId = sub, carrierId = carrier, values = values)

    private class FakeSource(private val access: HookFreeAccess, private val list: List<CarrierConfigUpdate>) : CarrierConfigSource {
        override suspend fun probe(): HookFreeAccess = access
        override fun updates(): Flow<CarrierConfigUpdate> = list.asFlow()
    }

    private suspend fun events(vararg updates: CarrierConfigUpdate) =
        CarrierConfigCollector(FakeSource(HookFreeAccess.EXPOSED, updates.toList()), testStamper()).events().toList()

    @Test
    fun theFirstConfigurationIsABaselineAndAChangeIsPublishedWithItsKeys() = runTest {
        val before = mapOf("carrier_volte_available_bool" to true, "imssms_retry_count_int" to 3, "apn_name_string" to "synthetic.apn")
        val after = mapOf("carrier_volte_available_bool" to false, "imssms_retry_count_int" to 3, "apn_name_string" to "other.apn", "new_key_int" to 5)

        val event = events(update(values = before), update(values = after)).single()

        assertEquals(Source.SOURCE_FW, event.source)
        assertEquals(0, event.sim)
        val body = event.carrier_mgmt_session!!
        assertEquals(CarrierMgmtSession.Kind.KIND_CARRIER_CONFIG_PUSH, body.kind)
        assertFalse(body.network_trusted)
        assertEquals(3, body.config_changes_total)
        assertEquals(listOf("apn_name_string", "carrier_volte_available_bool", "new_key_int"), body.config_changes.map { it.key })
        val volte = body.config_changes.single { it.key == "carrier_volte_available_bool" }
        assertEquals("true", volte.before)
        assertEquals("false", volte.after)
        val added = body.config_changes.single { it.key == "new_key_int" }
        assertEquals("", added.before)
        assertEquals("5", added.after)
        // Text values are hashed: the name never appears.
        val apn = body.config_changes.single { it.key == "apn_name_string" }
        assertTrue(apn.before.startsWith("h:") && apn.after.startsWith("h:") && apn.before != apn.after)
        assertFalse(body.toString().contains("synthetic.apn"))
    }

    @Test
    fun noChangeAnotherCarrierOrARemovedSimGivesNoEvent() = runTest {
        val values = mapOf("carrier_volte_available_bool" to true)
        val changed = mapOf("carrier_volte_available_bool" to false)
        assertTrue(events(update(values = values), update(values = values)).isEmpty())
        // Another carrier is a new baseline.
        assertTrue(events(update(values = values), update(carrier = 2, values = changed)).isEmpty())
        // A removed SIM forgets the baseline, so the next configuration is a baseline again.
        assertTrue(events(update(values = values), update(sub = null, carrier = null, values = emptyMap()), update(values = changed)).isEmpty())
    }

    @Test
    fun eachSlotHasItsOwnBaseline() = runTest {
        val a = mapOf("k_bool" to true)
        val b = mapOf("k_bool" to false)
        val out = events(update(slot = 0, values = a), update(slot = 1, values = b), update(slot = 1, values = a))
        assertEquals(listOf(1), out.map { it.sim })
    }

    @Test
    fun theListIsCutTo32WithTheTotalKept() = runTest {
        val before = (1..40).associate { "key_${it}_int" to 1 }
        val after = (1..40).associate { "key_${it}_int" to 2 }
        val body = events(update(values = before), update(values = after)).single().carrier_mgmt_session!!
        assertEquals(CarrierConfigDiff.MAX_CHANGES, body.config_changes.size)
        assertEquals(40, body.config_changes_total)
    }

    private class MemoryStore(
        var saved: Map<Int, CarrierConfigBaseline> = emptyMap(),
        private val failLoad: Boolean = false,
        private val failSave: Boolean = false,
    ) : CarrierConfigBaselineStore {
        var saves = 0

        override fun load(): Map<Int, CarrierConfigBaseline> = if (failLoad) throw IOException("bad file") else saved

        override fun save(baselines: Map<Int, CarrierConfigBaseline>) {
            saves++
            if (failSave) throw IOException("disk full")
            saved = baselines
        }
    }

    private suspend fun eventsWith(store: CarrierConfigBaselineStore, vararg updates: CarrierConfigUpdate) =
        CarrierConfigCollector(FakeSource(HookFreeAccess.EXPOSED, updates.toList()), testStamper(), store, Dispatchers.Unconfined).events().toList()

    @Test
    fun aStoredBaselineMakesTheFirstChangeAfterAStartVisible() = runTest {
        val store = MemoryStore(mapOf(0 to CarrierConfigBaseline(1, mapOf("k_bool" to "true"))))
        val body = eventsWith(store, update(values = mapOf("k_bool" to false))).single().carrier_mgmt_session!!
        assertEquals(listOf("k_bool"), body.config_changes.map { it.key })
        // The new configuration is saved as the next baseline.
        assertEquals(mapOf("k_bool" to "false"), store.saved.getValue(0).values)
    }

    @Test
    fun theBaselineIsSavedOnlyWhenItChangesAndARemovedSimClearsIt() = runTest {
        val store = MemoryStore()
        val values = mapOf("k_bool" to true)
        eventsWith(store, update(values = values), update(values = values))
        assertEquals(1, store.saves)
        eventsWith(store, update(sub = null, carrier = null, values = emptyMap()))
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun aStoredValueThatIsNotHashedOrAnUnknownSlotIsDropped() = runTest {
        val store = MemoryStore(
            mapOf(
                0 to CarrierConfigBaseline(1, mapOf("k_string" to "raw text", "k_bool" to "true")),
                9 to CarrierConfigBaseline(1, mapOf("k_bool" to "true")),
            ),
        )
        val body = eventsWith(store, update(values = mapOf("k_bool" to true, "k_string" to "raw text"))).single().carrier_mgmt_session!!
        // The raw stored text was dropped, so the key counts as added with its hash.
        assertEquals(listOf("k_string"), body.config_changes.map { it.key })
        assertEquals("", body.config_changes.single().before)
        assertFalse(store.saved.containsKey(9))
    }

    @Test
    fun aFailingStoreStillPublishesChangesFromMemory() = runTest {
        val broken = MemoryStore(failLoad = true, failSave = true)
        val out = eventsWith(broken, update(values = mapOf("k_bool" to true)), update(values = mapOf("k_bool" to false)))
        assertEquals(1, out.size)
    }

    @Test
    fun probeProvidesOnlyAfterTheSourceReturnedData() = runTest {
        val exposed = CarrierConfigCollector(FakeSource(HookFreeAccess.EXPOSED, emptyList()), testStamper()).probe()
        val denied = CarrierConfigCollector(FakeSource(HookFreeAccess.NOT_EXPOSED, emptyList()), testStamper()).probe()
        assertEquals(AvailabilityStatus.AVAILABLE, exposed.getValue(CarrierConfigCollector.CAPABILITY).status)
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, denied.getValue(CarrierConfigCollector.CAPABILITY).status)
    }

    @Test
    fun anUnknownProbeIsNotVerifiedNeverAvailableSoTheCollectorStillRuns() = runTest {
        val unknown = CarrierConfigCollector(FakeSource(HookFreeAccess.UNKNOWN, emptyList()), testStamper()).probe()
        assertEquals(AvailabilityStatus.UNVERIFIED, unknown.getValue(CarrierConfigCollector.CAPABILITY).status)
    }
}
