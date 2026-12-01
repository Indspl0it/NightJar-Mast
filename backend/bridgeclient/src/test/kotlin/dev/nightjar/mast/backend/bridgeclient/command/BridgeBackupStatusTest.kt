package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import org.junit.Test
import java.io.ByteArrayOutputStream

class BridgeBackupStatusTest {

    private class Payload {
        private val out = ByteArrayOutputStream()

        fun u8(value: Int) = apply { out.write(value) }

        fun u32(value: Long) = apply { for (i in 0 until 4) out.write(((value ushr (8 * i)) and 0xFF).toInt()) }

        fun u64(value: Long) = apply { for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xFF).toInt()) }

        fun text(value: String) = apply {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }

        fun bytes(value: Int, count: Int) = apply { repeat(count) { out.write(value) } }

        fun build(): ByteArray = out.toByteArray()
    }

    /** The fixed head of the status, as the bridge writes it. */
    private fun head(phase: Int, error: String = ""): Payload = Payload()
        .u8(1).u8(phase)
        .u32(8).u32(3)
        .u64(1_000).u64(400).u64(90_000).u64(1_234).u64(1_700_000_000_000)
        .text(error)

    @Test
    fun aValidBackupIsReadWithItsDigestAndEntries() {
        val payload = head(phase = 2)
            .u8(1)
            .bytes(0xCD, 32)
            .u64(1_700_000_000_000)
            .text("MPSS.TEST.1.0")
            .text("1700000000000")
            .u8(2)
            .text("modemst1").u64(4_096).bytes(0xAB, 32)
            .text("fsg").u64(8_192).bytes(0x01, 32)
            .build()

        val status = BridgeBackupStatus.of(CommandOutcome.Success(payload))

        assertThat(status).isNotNull()
        status!!
        assertThat(status.job).isEqualTo(
            BridgeBackupStatus.Job(
                phase = BridgeBackupStatus.Phase.DONE,
                totalPartitions = 8,
                donePartitions = 3,
                totalBytes = 1_000,
                doneBytes = 400,
                limitMs = 90_000,
                elapsedMs = 1_234,
                startedUnixMs = 1_700_000_000_000,
                errorCode = "",
            ),
        )
        val backup = status.backup!!
        assertThat(backup.manifestSha256).isEqualTo("cd".repeat(32))
        assertThat(backup.modemBuild).isEqualTo("MPSS.TEST.1.0")
        assertThat(backup.locationOf("fsg")).isEqualTo("1700000000000/fsg.img")
        assertThat(backup.entries).containsExactly(
            BridgeBackupStatus.Entry("modemst1", 4_096, "ab".repeat(32)),
            BridgeBackupStatus.Entry("fsg", 8_192, "01".repeat(32)),
        ).inOrder()
        assertThat(status.noBackupReason).isEmpty()
    }

    @Test
    fun noBackupGivesTheReasonAndAFailedJobItsCode() {
        val payload = head(phase = 3, error = BridgeBackupStatus.ERROR_TIMEOUT)
            .u8(0)
            .text(BridgeBackupStatus.REASON_BUILD_UNKNOWN)
            .build()

        val status = BridgeBackupStatus.parse(payload)!!

        assertThat(status.job.phase).isEqualTo(BridgeBackupStatus.Phase.FAILED)
        assertThat(status.job.errorCode).isEqualTo(BridgeBackupStatus.ERROR_TIMEOUT)
        assertThat(status.backup).isNull()
        assertThat(status.noBackupReason).isEqualTo(BridgeBackupStatus.REASON_BUILD_UNKNOWN)
    }

    @Test
    fun aMalformedPayloadOrAnotherOutcomeGivesNull() {
        val good = head(phase = 0).u8(0).text("no_valid_backup").build()
        assertThat(BridgeBackupStatus.parse(good)).isNotNull()
        // Every cut of a good payload is short.
        for (length in 0 until good.size) {
            assertThat(BridgeBackupStatus.parse(good.copyOf(length))).isNull()
        }
        assertThat(BridgeBackupStatus.parse(good + byteArrayOf(0))).isNull()
        val otherVersion = good.copyOf().also { it[0] = 2 }
        assertThat(BridgeBackupStatus.parse(otherVersion)).isNull()
        val badPhase = good.copyOf().also { it[1] = 9 }
        assertThat(BridgeBackupStatus.parse(badPhase)).isNull()
        val negative = Payload().u8(1).u8(1).u32(0).u32(0).u64(-1L).u64(0).u64(0).u64(0).u64(0).text("")
            .u8(0).text("").build()
        assertThat(BridgeBackupStatus.parse(negative)).isNull()
        val control = head(phase = 0).u8(0).text("a\u0001b").build()
        assertThat(BridgeBackupStatus.parse(control)).isNull()
        assertThat(BridgeBackupStatus.of(CommandOutcome.Timeout)).isNull()
        assertThat(BridgeBackupStatus.of(CommandOutcome.Failed("x"))).isNull()
    }
}
