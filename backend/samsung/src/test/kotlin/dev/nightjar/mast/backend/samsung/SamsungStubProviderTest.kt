package dev.nightjar.mast.backend.samsung

import app.cash.turbine.test
import dev.nightjar.mast.backend.samsung.di.SamsungBackendModule
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.profile.BackendIds
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SamsungStubProviderTest {
    private val provider = SamsungStubProvider()

    @Test
    fun the_stub_advertises_and_probes_nothing() = runTest {
        assertEquals(BackendIds.SAMSUNG, provider.backendId)
        assertTrue(provider.meta.provides.isEmpty())
        assertTrue(provider.meta.requires.isEmpty())
        for (level in InstallLevel.entries) {
            assertTrue(provider.probe(ProbeContext(installLevel = level, sims = emptyList(), profile = null)).isEmpty())
        }
    }

    @Test
    fun the_event_stream_completes_with_no_event() = runTest {
        provider.events().test { awaitComplete() }
        provider.start(ObservationConfig(MaskSet.BASELINE))
        provider.events().test { awaitComplete() }
    }

    @Test
    fun the_health_stays_stopped_with_no_reason() = runTest {
        assertEquals(ProviderHealth.STOPPED, provider.health.value)
        provider.start(ObservationConfig(MaskSet.BASELINE))
        assertEquals(ProviderHealth.STOPPED, provider.health.value)
        provider.stop()
        provider.stop()
        assertEquals(ProviderHealth.STOPPED, provider.health.value)
    }

    @Test
    fun the_contract_lists_catalog_capabilities_that_the_stub_does_not_provide() {
        assertTrue(ShannonContract.FUTURE_CAPABILITIES.isNotEmpty())
        for (id in ShannonContract.FUTURE_CAPABILITIES) {
            assertTrue(id in CapabilityCatalog, "not in the catalog: ${id.value}")
            assertTrue(id !in provider.meta.provides)
        }
    }

    @Test
    fun the_module_binds_the_one_stub_instance() {
        val stub = SamsungBackendModule.provideSamsungStubProvider()
        assertSame(stub, SamsungBackendModule.bindObservationProvider(stub))
    }

    @Test
    fun vendor_data_goes_out_as_a_generic_event() {
        val event = SamsungVendorEvents.generic(
            type = "samsung.trace.cp_crash",
            fields = mapOf("b" to "2", "a" to "1"),
            seq = 7,
            tsElapsedNs = 1_000,
            tsWallMs = 2_000,
            source = Source.SOURCE_UNSPECIFIED,
        )
        val generic = event.generic_event
        requireNotNull(generic)
        assertEquals("samsung.trace.cp_crash", generic.type)
        assertEquals(listOf("a", "b"), generic.fields.keys.toList())
        assertEquals(BackendIds.SAMSUNG, event.backend)
        assertEquals(Confidence.CONFIDENCE_LOW, event.confidence)
        assertEquals(SamsungVendorEvents.DEVICE_SIM, event.sim)
        assertEquals(7L, event.seq)
    }

    @Test
    fun bad_generic_events_are_refused() {
        fun build(
            type: String = "samsung.x",
            fields: Map<String, String> = emptyMap(),
            seq: Long = 0,
            ts: Long = 0,
            sim: Int = -1,
        ) = SamsungVendorEvents.generic(type, fields, seq, ts, 0, Source.SOURCE_UNSPECIFIED, sim)

        build()
        for (type in listOf("", "samsung", "samsung.", "qualcomm.x", "samsung.Upper", "samsung..x")) {
            assertFailsWith<IllegalArgumentException>(type) { build(type = type) }
        }
        assertFailsWith<IllegalArgumentException> { build(fields = mapOf("Bad Key" to "v")) }
        assertFailsWith<IllegalArgumentException> { build(fields = mapOf("k" to "v".repeat(257))) }
        assertFailsWith<IllegalArgumentException> { build(fields = (0..32).associate { "k$it" to "v" }) }
        assertFailsWith<IllegalArgumentException> { build(seq = -1) }
        assertFailsWith<IllegalArgumentException> { build(ts = -1) }
        assertFailsWith<IllegalArgumentException> { build(sim = -2) }
        build(fields = (0 until 32).associate { "k$it" to "v".repeat(256) }, sim = 1)
    }
}
