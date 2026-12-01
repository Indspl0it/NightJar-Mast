package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.MaskSet
import org.junit.Test

class BridgeSessionConfigTest {

    private fun config(
        salt: Int = 32,
        profile: Int = 4,
        sig: Int = 64,
        uid: Int = 10_123,
        pin: Int = 32,
        maskSet: MaskSet = MaskSet.MASK_SET_STANDARD,
        customMask: Int = 0,
    ) = BridgeSessionConfig(
        appVersion = "1.0-test",
        identifierSalt = ByteArray(salt),
        profileBytes = ByteArray(profile),
        profileSig = ByteArray(sig),
        qdbSha256 = ByteArray(32),
        qdbs = emptyList(),
        appUid = uid,
        certPin = ByteArray(pin),
        maskSet = maskSet,
        customMask = ByteArray(customMask),
    )

    @Test
    fun validValuesHaveNoProblem() {
        assertThat(config().problem()).isNull()
        assertThat(config(maskSet = MaskSet.MASK_SET_CUSTOM, customMask = 8).problem()).isNull()
    }

    @Test
    fun eachInvalidValueHasItsCode() {
        assertThat(config(salt = 31).problem()).isEqualTo("config_salt_length")
        assertThat(config(profile = 0).problem()).isEqualTo("config_profile_empty")
        assertThat(config(sig = 0).problem()).isEqualTo("config_profile_unsigned")
        assertThat(config(uid = -1).problem()).isEqualTo("config_app_uid_invalid")
        assertThat(config(pin = 20).problem()).isEqualTo("config_cert_pin_length")
        assertThat(config(maskSet = MaskSet.MASK_SET_UNSPECIFIED).problem()).isEqualTo("config_mask_set_unknown")
        assertThat(config(maskSet = MaskSet.MASK_SET_CUSTOM).problem()).isEqualTo("config_custom_mask_empty")
        assertThat(config(customMask = 4).problem()).isEqualTo("config_custom_mask_unexpected")
    }

    @Test
    fun toStringShowsNoSecret() {
        val text = testConfig().toString()
        assertThat(text).doesNotContain("identifierSalt")
        assertThat(text).doesNotContain("certPin")
        assertThat(text).contains("profile=4 bytes")
    }

    @Test
    fun sanitizeCodeKeepsOnlySafeCharactersWithALimit() {
        assertThat(BridgeClient.sanitizeCode("profile_signature_invalid")).isEqualTo("profile_signature_invalid")
        assertThat(BridgeClient.sanitizeCode("Bad Code!\u0007")).isEqualTo("badcode")
        assertThat(BridgeClient.sanitizeCode("")).isEqualTo("unspecified")
        assertThat(BridgeClient.sanitizeCode("x".repeat(500))).hasLength(48)
    }

    @Test
    fun onlyConfigureCodesCountAsConfigureRefusal() {
        listOf(
            "profile_signature_invalid",
            "profile_store_failed",
            "cert_pin_unset",
            "qdb_not_in_profile",
            "app_uid_invalid",
            "configure_busy",
        ).forEach { assertThat(BridgeClient.isConfigureRefusal(it)).isTrue() }
        listOf("invalid_id", "busy", "unspecified").forEach {
            assertThat(BridgeClient.isConfigureRefusal(it)).isFalse()
        }
    }

    @Test
    fun ringRangeChecks() {
        assertThat(BridgeClient.isValidRing(null, null)).isTrue()
        assertThat(BridgeClient.isValidRing(1L, 5L)).isTrue()
        assertThat(BridgeClient.isValidRing(1L, null)).isFalse()
        assertThat(BridgeClient.isValidRing(6L, 5L)).isFalse()
        assertThat(BridgeClient.isValidRing(-1L, 5L)).isFalse()
        assertThat(BridgeClient.isValidRing(0L, Long.MAX_VALUE)).isFalse()
    }
}
