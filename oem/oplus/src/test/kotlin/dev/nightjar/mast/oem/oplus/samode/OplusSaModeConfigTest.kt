package dev.nightjar.mast.oem.oplus.samode

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OplusSaModeConfigTest {
    private val ids = mapOf("get_code" to 49L, "set_code" to 50L, "reader_uid" to 1001L, "on_mode" to 3L, "max_mode" to 4L)
    private val config = checkNotNull(OplusSaModeConfig.fromProfile(ids, listOf("oplus_telephony_ext")))

    @Test
    fun `the profile values build the configuration`() {
        assertThat(config).isEqualTo(OplusSaModeConfig("oplus_telephony_ext", 49, 50, 1001, 3, 4))
    }

    @Test
    fun `the re-apply delay is optional and checked`() {
        val service = listOf("oplus_telephony_ext")
        assertThat(config.reapplyDelaySeconds).isEqualTo(0)
        assertThat(OplusSaModeConfig.fromProfile(ids + ("reapply_delay_s" to 90L), service)?.reapplyDelaySeconds)
            .isEqualTo(90)
        assertThat(OplusSaModeConfig.fromProfile(ids + ("reapply_delay_s" to 100_000L), service)).isNull()
    }

    @Test
    fun `a missing or wrong profile value gives no configuration`() {
        assertThat(OplusSaModeConfig.fromProfile(null, listOf("oplus_telephony_ext"))).isNull()
        assertThat(OplusSaModeConfig.fromProfile(ids, null)).isNull()
        assertThat(OplusSaModeConfig.fromProfile(ids, listOf("a", "b"))).isNull()
        assertThat(OplusSaModeConfig.fromProfile(ids - "set_code", listOf("oplus_telephony_ext"))).isNull()
        assertThat(OplusSaModeConfig.fromProfile(ids + ("on_mode" to 9L), listOf("oplus_telephony_ext"))).isNull()
        assertThat(OplusSaModeConfig.fromProfile(ids, listOf("bad name; reboot"))).isNull()
    }

    @Test
    fun `the read command runs as the reader uid and the set script as root`() {
        assertThat(config.readCommand(1)).isEqualTo("service call oplus_telephony_ext 49 i32 1")
        assertThat(config.readerUid).isEqualTo(1001)
        assertThat(config.writeScript(0, 1)).isEqualTo("service call oplus_telephony_ext 50 i32 0 i32 1\n")
    }

    @Test
    fun `a service call result gives its int, and an exception gives null`() {
        assertThat(OplusSaModeConfig.resultOf("Result: Parcel(\t00000000 00000003   '........')")).isEqualTo(3)
        assertThat(OplusSaModeConfig.resultOf("Result: Parcel(00000000 00000001   '........')")).isEqualTo(1)
        val thrown = "Result: Parcel(\n0x00000000: fffffffc 0000001f 00740041 00650074 '........A.t.t.e.'"
        assertThat(OplusSaModeConfig.resultOf(thrown)).isNull()
        assertThat(OplusSaModeConfig.resultOf("service: not found")).isNull()
    }

    @Test
    fun `the shell port parses reads and checks the set answer`() = runTest {
        val scripts = mutableListOf<Pair<String, Int?>>()
        var answer = "Result: Parcel(\t00000000 00000003   '........')"
        val port = ShellOplusSaModePort({ script, asUid -> scripts += script to asUid; answer }, { config })

        assertThat(port.read(0)).isEqualTo(3)
        answer = "Result: Parcel(\t00000000 00000001   '........')"
        assertThat(port.write(0, 1)).isTrue()
        answer = "Result: Parcel(\t00000000 00000000   '........')"
        assertThat(port.write(0, 1)).isFalse()
        assertThat(port.write(0, 9)).isFalse()
        // The read runs as the reader uid, the set as root. The out-of-range mode never runs.
        assertThat(scripts).containsExactly(
            "service call oplus_telephony_ext 49 i32 0" to 1001,
            "service call oplus_telephony_ext 50 i32 0 i32 1\n" to null,
            "service call oplus_telephony_ext 50 i32 0 i32 1\n" to null,
        ).inOrder()
    }

    @Test
    fun `a mode outside the profile range is not a read`() = runTest {
        val port = ShellOplusSaModePort({ _, _ -> "Result: Parcel(\t00000000 0000000c   '........')" }, { config })
        assertThat(port.read(0)).isNull()
    }

    @Test
    fun `the memory text keeps each slot`() {
        val text = SaModeMemoryCodec.encode(mapOf(1 to 3, 0 to 4))
        assertThat(text).isEqualTo("0=4\n1=3\n")
        assertThat(SaModeMemoryCodec.decode(text)).isEqualTo(mapOf(0 to 4, 1 to 3))
        assertThat(SaModeMemoryCodec.decode("")).isEmpty()
        assertThat(SaModeMemoryCodec.decode("x=1\n")).isNull()
    }
}
