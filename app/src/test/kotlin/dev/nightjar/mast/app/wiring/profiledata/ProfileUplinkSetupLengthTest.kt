package dev.nightjar.mast.app.wiring.profiledata

import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.UplinkSetupLength
import dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.UplinkSetupLogCode
import dev.nightjar.mast.portability.Profiles
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class ProfileUplinkSetupLengthTest {
    private val chipsets = Profiles.chipsets()
    private val reference = Profiles.bundled(ProfileIds.ONEPLUS13_CPH2649).profile
    private val failures = ArrayList<String>()

    private fun source(
        profile: () -> DeviceProfile?,
        maker: String? = null,
        catalog: ChipsetCatalog = chipsets,
    ) = ProfileUplinkSetupLength(profile, { maker }, catalog) { message, _ -> failures += message }

    @Test
    fun `the reference profile gives the length of the reference modem and the Qualcomm log code`() {
        val target = source({ reference })

        assertEquals(53, target.length())
        assertEquals(0xB821, target.logCode())
    }

    @Test
    fun `the generic Qualcomm profile gets the family default, so counting works as before`() {
        val target = source({ Profiles.bundled(ProfileIds.GENERIC_QUALCOMM).profile })

        assertEquals(53, target.length())
        assertEquals(0xB821, target.logCode())
    }

    @Test
    fun `an unmatched Qualcomm phone gets the family values from the maker property`() {
        val target = source({ null }, maker = "QTI")

        assertEquals(53, target.length())
        assertEquals(0xB821, target.logCode())
    }

    @Test
    fun `a profile value wins over the family default`() {
        val own = reference.copy(uplinkSetupLength = 61)

        assertEquals(61, source({ own }).length())
    }

    @Test
    fun `families without the log, an unknown maker and no data give nothing`() {
        for (id in listOf(ProfileIds.GENERIC_AOSP, "generic-mediatek", "generic-shannon")) {
            val generic = Profiles.bundled(id).profile
            val target = source({ generic })
            assertNull(target.length(), id)
            assertNull(target.logCode(), id)
        }
        for (maker in listOf("MediaTek", "Google", "Acme Silicon", null)) {
            val target = source({ null }, maker = maker)
            assertNull(target.length(), maker)
            assertNull(target.logCode(), maker)
        }
        val empty = source({ reference }, catalog = ChipsetCatalog.EMPTY)
        assertEquals(53, empty.length())
        assertNull(empty.logCode())
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun `a read failure gives nothing, is reported once and is not read again`() {
        val reads = AtomicInteger()
        val target = source({
            reads.incrementAndGet()
            throw IllegalStateException("broken")
        })

        assertNull(target.length())
        assertNull(target.logCode())
        assertEquals(1, reads.get())
        assertEquals(1, failures.size)
    }

    @Test
    fun `the analyzer reads the values through the optional bindings`() {
        val target = source({ reference })

        assertEquals(53, UplinkSetupLength.lengthOf(Optional.of(target)))
        assertEquals(0xB821, UplinkSetupLogCode.codeOf(Optional.of(target)))
        assertNull(UplinkSetupLength.lengthOf(Optional.empty()))
        assertNull(UplinkSetupLogCode.codeOf(Optional.empty()))
    }
}
