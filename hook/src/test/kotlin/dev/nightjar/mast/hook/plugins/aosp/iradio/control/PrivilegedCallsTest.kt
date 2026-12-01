package dev.nightjar.mast.hook.plugins.aosp.iradio.control

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PrivilegedCallsTest {
    private class FakeTelephony : PrivilegedTelephony {
        val masks = mutableMapOf(0 to ALL, 1 to ALL)
        val writes = mutableListOf<String>()
        var nullCipher = true
        var disclosure = false
        var cipherNotes = false
        var unsupportedSecurity = false
        var ignoreWrites = false
        var failOnRead = false

        override fun allowedNetworkTypes(slot: Int, reason: Int): Long {
            if (failOnRead) throw TelephonyCallException(unsupported = false, "no_subscription")
            assertThat(reason).isEqualTo(PrivilegedCalls.REASON_ENABLE_2G)
            return masks.getValue(slot)
        }

        override fun setAllowedNetworkTypes(slot: Int, reason: Int, bitmask: Long) {
            writes += "types:$slot"
            if (!ignoreWrites) masks[slot] = bitmask
        }

        override fun nullCipherAllowed(): Boolean = nullCipher

        override fun setNullCipherAllowed(allowed: Boolean) {
            writes += "null_cipher:$allowed"
            nullCipher = allowed
        }

        override fun identifierDisclosureNotifications(): Boolean = security { disclosure }

        override fun setIdentifierDisclosureNotifications(on: Boolean) {
            security { writes += "disclosure:$on" }
            disclosure = on
        }

        override fun nullCipherNotifications(): Boolean = security { cipherNotes }

        override fun setNullCipherNotifications(on: Boolean) {
            security { writes += "cipher_notes:$on" }
            cipherNotes = on
        }

        private fun <T> security(block: () -> T): T {
            if (unsupportedSecurity) throw TelephonyCallException(unsupported = true, "modem_unsupported")
            return block()
        }
    }

    private val telephony = FakeTelephony()
    private val calls = PrivilegedCalls { telephony }

    @Test
    fun disallowing2GReadsBackAndReturnsThePriorAndNewMasks() {
        val result = calls.setAllowed2G(0, allowed = false)

        val expected = ALL and PrivilegedCalls.BITMASK_2G.inv()
        assertThat(result).isEqualTo(PrivilegedResult.Applied(ALL.toString(), expected.toString()))
        assertThat(telephony.masks[0]).isEqualTo(expected)
        assertThat(telephony.masks[1]).isEqualTo(ALL)
        assertThat(calls.setAllowed2G(0, allowed = true)).isEqualTo(PrivilegedResult.Applied(expected.toString(), ALL.toString()))
    }

    @Test
    fun aValueThatIsAlreadySetWritesNothing() {
        assertThat(calls.setAllowed2G(1, allowed = true)).isEqualTo(PrivilegedResult.Applied(ALL.toString(), ALL.toString()))
        telephony.nullCipher = false
        assertThat(calls.requireCipher(true)).isEqualTo(PrivilegedResult.Applied("true", "true"))
        assertThat(telephony.writes).isEmpty()
    }

    @Test
    fun aReadBackMismatchIsAFailureWithThePriorValue() {
        telephony.ignoreWrites = true

        assertThat(calls.setAllowed2G(0, allowed = false)).isEqualTo(PrivilegedResult.Failed("read_back_mismatch", ALL.toString()))
    }

    @Test
    fun requiringCipherTurnsOffTheNullCipherPreference() {
        assertThat(calls.requireCipher(true)).isEqualTo(PrivilegedResult.Applied("false", "true"))
        assertThat(telephony.writes).containsExactly("null_cipher:false")
    }

    @Test
    fun transparencyCallsThatTheModemLacksAreUnsupported() {
        telephony.unsupportedSecurity = true

        assertThat(calls.setIdentifierTransparency(true)).isEqualTo(PrivilegedResult.Unsupported("modem_unsupported"))
        assertThat(calls.setSecurityAlgorithmsUpdated(true)).isEqualTo(PrivilegedResult.Unsupported("modem_unsupported"))
        assertThat(telephony.writes).isEmpty()

        telephony.unsupportedSecurity = false
        assertThat(calls.setIdentifierTransparency(true)).isEqualTo(PrivilegedResult.Applied("false", "true"))
        assertThat(calls.setSecurityAlgorithmsUpdated(true)).isEqualTo(PrivilegedResult.Applied("false", "true"))
    }

    @Test
    fun n1IsNeverCalled() {
        assertThat(calls.setN1Mode(true)).isEqualTo(PrivilegedResult.Unsupported("no_app_api"))
        assertThat(telephony.writes).isEmpty()
    }

    @Test
    fun badInputNoPhoneProcessAndCallFailuresAreReported() {
        assertThat(calls.setAllowed2G(8, allowed = false)).isEqualTo(PrivilegedResult.Refused("bad_slot"))
        assertThat(calls.setAllowed2G(-1, allowed = false)).isEqualTo(PrivilegedResult.Refused("bad_slot"))
        assertThat(PrivilegedCalls { null }.setAllowed2G(0, false))
            .isEqualTo(PrivilegedResult.Unsupported("no_phone_process"))
        assertThat(PrivilegedCalls { error("boom") }.requireCipher(true))
            .isEqualTo(PrivilegedResult.Unsupported("no_phone_process"))
        telephony.failOnRead = true
        assertThat(calls.setAllowed2G(0, allowed = false)).isEqualTo(PrivilegedResult.Failed("no_subscription", null))
        assertThat(telephony.writes).isEmpty()
    }

    @Test
    fun the2GMaskMatchesTheFramework() {
        // GSM 1 shl 15, GPRS 1 shl 0, EDGE 1 shl 1, CDMA 1 shl 3, 1xRTT 1 shl 6.
        assertThat(PrivilegedCalls.BITMASK_2G).isEqualTo(32_843L)
        assertThat(PrivilegedCalls.REASON_ENABLE_2G).isEqualTo(3)
    }

    private companion object {
        const val ALL: Long = 0xFFFFFL
    }
}
