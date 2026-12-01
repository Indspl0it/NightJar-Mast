package dev.nightjar.mast.research.celllock

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CellLockInputTest {
    private fun lte(arfcn: String = "1300", pci: String = "123") =
        CellLockForm(netType = LockNetType.LTE, arfcn = arfcn, pci = pci)

    private fun valid(form: CellLockForm) = assertIs<CellLockParse.Valid>(CellLockInput.parse(form)).request

    private fun invalid(form: CellLockForm) = assertIs<CellLockParse.Invalid>(CellLockInput.parse(form))

    @Test
    fun aFilledFormGivesTheRequest() {
        val request = valid(lte().copy(sim = 1, band = "3", scs = "0", lockMode = "2", enforce = true, enableGsm1900 = true))

        assertEquals(
            CellLockRequest(
                sim = 1,
                netType = LockNetType.LTE,
                arfcn = 1300,
                pci = 123,
                band = 3,
                scs = 0,
                lockMode = 2,
                enforce = true,
                enableGsm1900 = true,
            ),
            request,
        )
        assertEquals("sim2/lte/arfcn1300/pci123", request.target)
    }

    @Test
    fun emptyRequiredFieldsAreNotAnErrorYet() {
        val parsed = invalid(CellLockForm())

        assertEquals(emptySet(), parsed.bad)
        assertEquals(setOf(LockField.ARFCN, LockField.PCI), parsed.empty)
    }

    @Test
    fun anEmptyOptionalFieldIsNotValid() {
        val parsed = invalid(lte().copy(band = "", scs = " ", lockMode = ""))

        assertEquals(setOf(LockField.BAND, LockField.SCS, LockField.LOCK_MODE), parsed.bad)
        assertEquals(emptySet(), parsed.empty)
    }

    @Test
    fun theBoundsFollowTheNetworkType() {
        assertEquals(262_143, valid(lte(arfcn = "262143")).arfcn)
        assertEquals(setOf(LockField.ARFCN), invalid(lte(arfcn = "262144")).bad)
        assertEquals(503, valid(lte(pci = "503")).pci)
        assertEquals(setOf(LockField.PCI), invalid(lte(pci = "504")).bad)

        val nr = CellLockForm(netType = LockNetType.NR, arfcn = "3279165", pci = "1007")
        assertEquals(3_279_165, valid(nr).arfcn)
        assertEquals(1_007, valid(nr).pci)
        assertEquals(setOf(LockField.ARFCN, LockField.PCI), invalid(nr.copy(arfcn = "3279166", pci = "1008")).bad)
    }

    @Test
    fun theBoundsOfTheOptionalFieldsHold() {
        assertEquals(1_023, valid(lte().copy(band = "1023")).band)
        assertEquals(setOf(LockField.BAND), invalid(lte().copy(band = "1024")).bad)
        assertEquals(255, valid(lte().copy(scs = "255", lockMode = "255")).scs)
        assertEquals(setOf(LockField.SCS, LockField.LOCK_MODE), invalid(lte().copy(scs = "256", lockMode = "256")).bad)
    }

    @Test
    fun textThatIsNotADecimalNumberIsNotValid() {
        for (text in listOf("-1", "+5", "1.5", "0x10", "12a", "١٢٣", "9999999999999999999999")) {
            assertEquals(setOf(LockField.ARFCN), invalid(lte(arfcn = text)).bad, text)
        }
    }

    @Test
    fun leadingZerosAndSpacesAreRead() {
        assertEquals(1300, valid(lte(arfcn = " 001300 ")).arfcn)
        assertEquals(0, valid(lte(arfcn = "0", pci = "0")).arfcn)
    }

    @Test
    fun digitsOnlyKeepsDecimalDigitsAndCapsTheLength() {
        assertEquals("1234", CellLockInput.digitsOnly("1 2-3.4x"))
        assertEquals("", CellLockInput.digitsOnly("abc"))
        assertEquals(CellLockInput.MAX_DIGITS, CellLockInput.digitsOnly("1".repeat(50)).length)
        assertEquals("", CellLockInput.digitsOnly("١٢٣"))
    }

    @Test
    fun theRequestRefusesValuesOutsideItsBounds() {
        for (build in listOf<() -> CellLockRequest>(
            { CellLockRequest(sim = 2, netType = LockNetType.LTE, arfcn = 1, pci = 1) },
            { CellLockRequest(sim = -1, netType = LockNetType.LTE, arfcn = 1, pci = 1) },
            { CellLockRequest(sim = 0, netType = LockNetType.LTE, arfcn = 262_144, pci = 1) },
            { CellLockRequest(sim = 0, netType = LockNetType.LTE, arfcn = 1, pci = 504) },
            { CellLockRequest(sim = 0, netType = LockNetType.LTE, arfcn = 1, pci = 1, band = -1) },
        )) {
            assertTrue(runCatching(build).exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun theUnlockTargetNamesTheSimAndTheNetworkType() {
        assertEquals("sim1/lte", unlockTarget(0, LockNetType.LTE))
        assertEquals("sim2/nr", unlockTarget(1, LockNetType.NR))
    }
}
