package dev.nightjar.mast.store.export.redact

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnIdentifiersTest {

    private fun imsiMask(imsi: String, mnc: Int?) = OwnIdentifiers(imsis = listOf(OwnImsi(imsi, mnc))).entries.single().mask

    @Test
    fun subscriberIdentityKeepsCountryAndNetworkCodeAndLastTwoDigits() {
        assertEquals("001-01•01", imsiMask("001010000000001", 2))
        assertEquals("001-010•01", imsiMask("001010000000001", 3))
    }

    @Test
    fun unknownOrInvalidNetworkCodeLengthShowsOnlyTheCountryCode() {
        assertEquals("001•01", imsiMask("001010000000001", null))
        assertEquals("001•01", imsiMask("001010000000001", 4))
        assertEquals("001•01", imsiMask("001010000000001", 0))
    }

    @Test
    fun shortSubscriberIdentityAlwaysHidesTheMiddle() {
        // 6 digits: country code, network code and last 2 digits would show every digit.
        assertEquals("001•12", imsiMask("001012", 2))
        assertEquals("001•23", imsiMask("0010123", 2))
        assertEquals("001-01•34", imsiMask("00101234", 2)) }

    @Test
    fun otherKindsKeepOnlyTheLastTwoDigits() {
        val own = OwnIdentifiers(imeis = listOf("991234567890123"), iccids = listOf("8999112233445566778"), msisdns = listOf("+15550100001"))
        val masks = own.entries.associate { it.digits to it.mask }
        assertEquals("•23", masks["991234567890123"])
        assertEquals("•78", masks["8999112233445566778"])
        assertEquals("•01", masks["15550100001"])
    }

    @Test
    fun deviceIdentityAddsTheFormWithoutCheckDigit() {
        val digits = OwnIdentifiers(imeis = listOf("991234567890123")).entries.map { it.digits }
        assertEquals(listOf("991234567890123", "99123456789012"), digits)

        val sv = OwnIdentifiers(imeis = listOf("9912345678901201")).entries.map { it.digits }
        assertEquals(listOf("9912345678901201", "99123456789012"), sv)
    }

    @Test
    fun phoneNumberAddsTheNationalForm() {
        val digits = OwnIdentifiers(msisdns = listOf("+1 555-010-0001")).entries.map { it.digits }
        assertEquals(listOf("15550100001", "5550100001"), digits)

        val short = OwnIdentifiers(msisdns = listOf("5550100001")).entries.map { it.digits }
        assertEquals(listOf("5550100001"), short)
    }

    @Test
    fun separatorsPlusSignAndCardFillerAreRemoved() {
        val own = OwnIdentifiers(
            imsis = listOf(OwnImsi(" 001 01 0000000001 ", 2)),
            iccids = listOf("8999112233445566778F"),
            msisdns = listOf("+1 (555) 010.0001"),
        )
        val digits = own.entries.map { it.digits }.toSet()
        assertTrue("001010000000001" in digits)
        assertTrue("8999112233445566778" in digits)
        assertTrue("15550100001" in digits)
        assertEquals(0, own.rejected)
    }

    @Test
    fun invalidValuesAreCountedAndNotUsed() {
        val own = OwnIdentifiers(
            imsis = listOf(OwnImsi("00101ABC0000001", 2), OwnImsi("", null)),
            imeis = listOf("123"),
            iccids = listOf("89991122"),
            msisdns = listOf("12345", "1234567890123456"),
        )
        assertTrue(own.entries.isEmpty())
        assertEquals(6, own.rejected)
    }

    @Test
    fun duplicatesAreUsedOneTime() {
        val own = OwnIdentifiers(imsis = listOf(OwnImsi("001010000000001", 2), OwnImsi("001010000000001", 2)))
        assertEquals(1, own.entries.size)
    }

    @Test
    fun entriesAreLongestFirstAndStable() {
        val first = RedactFixture.own().entries
        val second = RedactFixture.own().entries
        assertEquals(first, second)
        assertEquals(first.sortedByDescending { it.digits.length }.map { it.digits.length }, first.map { it.digits.length })
    }

    @Test
    fun noneHasNoEntries() {
        assertTrue(OwnIdentifiers.NONE.entries.isEmpty())
        assertEquals(0, OwnIdentifiers.NONE.rejected)
    }

    @Test
    fun toStringShowsOnlyAMaskedSubscriberIdentity() {
        val imsi = OwnImsi("001010000000001", 2)
        assertEquals("OwnImsi(imsi=•01, mncDigits=2)", imsi.toString())
        assertFalse("001010000000001" in "$imsi")
    }

    @Test
    fun toStringShowsOnlyMaskedDigitsOfEveryEntry() {
        val own = OwnIdentifiers(
            imsis = listOf(OwnImsi("001010000000001", 2)),
            imeis = listOf("991234567890123"),
            iccids = listOf("8999112233445566778"),
            msisdns = listOf("+15550100001"),
        )
        val text = own.entries.toString()
        for (entry in own.entries) assertFalse(entry.digits in text, "the digits of ${entry.kind} leak")
        val imsiEntry = own.entries.single { it.kind == IdentifierKind.IMSI }
        assertEquals("OwnIdentifier(kind=IMSI, digits=•01, mask=001-01•01)", imsiEntry.toString())
    }

    @Test
    fun aShortValueShowsOnlyTheMask() {
        assertEquals("•", logMask("1234"))
        assertEquals("•45", logMask("12345"))
        assertEquals("•", logMask(""))
    }
}
