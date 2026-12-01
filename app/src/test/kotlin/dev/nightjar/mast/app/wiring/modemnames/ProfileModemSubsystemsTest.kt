package dev.nightjar.mast.app.wiring.modemnames

import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.portability.Profiles
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class ProfileModemSubsystemsTest {
    private val modemNames = setOf("mss", "modem", "mpss")
    private val qualcomm = Profiles.bundled(ProfileIds.GENERIC_QUALCOMM).profile
    private val aosp = Profiles.bundled(ProfileIds.GENERIC_AOSP).profile
    private val reference = Profiles.bundled("oneplus13-cph2649").profile
    private val chipsets = Profiles.chipsets()

    private val generics: (String) -> DeviceProfile? = { id ->
        when (id) {
            ProfileIds.GENERIC_QUALCOMM -> qualcomm
            ProfileIds.GENERIC_AOSP -> aosp
            else -> null
        }
    }

    private fun names(matched: DeviceProfile?, soc: String?, generic: (String) -> DeviceProfile? = generics) =
        ProfileModemSubsystems.namesFor(matched, generic, soc, chipsets)

    @Test
    fun `the bundled profiles carry the modem names and generic aosp carries none`() {
        assertEquals(modemNames, qualcomm.modemSubsystems.toSet())
        assertEquals(modemNames, reference.modemSubsystems.toSet())
        assertTrue(aosp.modemSubsystems.isEmpty())
    }

    @Test
    fun `a matched device profile gives its own names`() {
        assertEquals(modemNames, names(reference, soc = null))
        val renamed = reference.copy(modemSubsystems = listOf("q6"))
        assertEquals(setOf("q6"), names(renamed, soc = "QTI"))
    }

    @Test
    fun `no match on a qualcomm chipset falls back to generic qualcomm`() {
        assertEquals(modemNames, names(null, soc = "QTI"))
        assertEquals(modemNames, names(null, soc = " qualcomm "))
        // A generic profile picked by its match block is not a real match: the chipset decides.
        assertEquals(modemNames, names(aosp, soc = "QTI"))
    }

    @Test
    fun `an unknown or other chipset gives no names`() {
        assertTrue(names(null, soc = null).isEmpty())
        assertTrue(names(null, soc = "Mediatek").isEmpty())
        assertTrue(names(qualcomm, soc = "Google").isEmpty())
        assertTrue(names(null, soc = "QTI", generic = { null }).isEmpty(), "generic profile missing")
    }

    @Test
    fun `a profile read failure gives no names and is read only once`() {
        var reads = 0
        var warnings = 0
        val failing = ProfileModemSubsystems(
            matched = {
                reads++
                throw IllegalStateException("assets closed")
            },
            generic = generics,
            socManufacturer = { "QTI" },
            chipsets = chipsets,
            warn = { _, _ -> warnings++ },
        )
        assertTrue(failing.names().isEmpty())
        assertTrue(failing.names().isEmpty())
        assertEquals(1, reads)
        assertEquals(1, warnings)
        val working = ProfileModemSubsystems({ reference }, generics, { null }, chipsets, { _, _ -> })
        assertEquals(modemNames, working.names())
    }
}
