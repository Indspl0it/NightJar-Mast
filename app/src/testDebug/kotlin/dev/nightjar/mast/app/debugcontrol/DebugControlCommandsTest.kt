package dev.nightjar.mast.app.debugcontrol

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DebugControlCommandsTest {
    @Test
    fun `a feature ID must be lower-case letters, digits and underscores`() {
        assertThat(DebugControlCommands.parseFeature("reject_backoff").getOrNull()).isEqualTo("reject_backoff")
        assertThat(DebugControlCommands.parseFeature(null).isFailure).isTrue()
        assertThat(DebugControlCommands.parseFeature("").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFeature("Reject").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFeature("a;rm").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFeature("1abc").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFeature("a".repeat(65)).isFailure).isTrue()
    }

    @Test
    fun `an override value is on, off or clear`() {
        assertThat(DebugControlCommands.parseOverrideValue("on").getOrNull()).isEqualTo("on")
        assertThat(DebugControlCommands.parseOverrideValue("off").getOrNull()).isEqualTo("off")
        val clear = DebugControlCommands.parseOverrideValue("clear")
        assertThat(clear.isSuccess).isTrue()
        assertThat(clear.getOrNull()).isNull()
        assertThat(DebugControlCommands.parseOverrideValue(null).isFailure).isTrue()
        assertThat(DebugControlCommands.parseOverrideValue("block").isFailure).isTrue()
    }

    @Test
    fun `a staged capture name is a plain file name`() {
        assertThat(DebugControlCommands.parseFileName("valid.qmdl").getOrNull()).isEqualTo("valid.qmdl")
        assertThat(DebugControlCommands.parseFileName(null).isFailure).isTrue()
        assertThat(DebugControlCommands.parseFileName("../x").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFileName("a/b").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFileName(".hidden").isFailure).isTrue()
        assertThat(DebugControlCommands.parseFileName("a".repeat(65)).isFailure).isTrue()
    }

    @Test
    fun `every command is listed once`() {
        assertThat(DebugControlCommands.ALL).containsNoDuplicates()
        assertThat(DebugControlCommands.ALL).containsAtLeast(
            DebugControlCommands.OVERRIDE,
            DebugControlCommands.READ,
            DebugControlCommands.JOURNAL,
            DebugControlCommands.BACKUP_START,
            DebugControlCommands.BACKUP_STATE,
            DebugControlCommands.CAPTURE_DECODE,
        )
    }
}
