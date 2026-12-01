package dev.nightjar.mast.ui.protect

import android.content.Context
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.home.ui.changeLogEntryOf
import dev.nightjar.mast.ui.protect.home.ui.failureReasonRes
import dev.nightjar.mast.ui.protect.home.ui.failureText
import dev.nightjar.mast.ui.protect.home.ui.outcomeNote
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class ChangeReasonTextTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun entry(
        outcome: ChangeOutcome,
        held: HeldReason? = null,
        failure: String? = null,
        featureId: String = "block_2g",
        from: String? = "off",
        to: String = "on",
    ) = ChangeEntry(
        atMs = 1_000L,
        featureId = featureId,
        sim = SimSlot(0),
        fromValue = from,
        toValue = to,
        source = ChangeSource.YOU,
        outcome = outcome,
        readbackMs = 1_000L.takeIf { outcome == ChangeOutcome.READ_BACK },
        heldReason = held,
        failureReason = failure,
    )

    @Test
    fun `a known failure key gives its cause after the generic words`() {
        assertThat(failureText(context, "readback_mismatch")).isEqualTo("write failed (read-back differs)")
        assertThat(failureText(context, "no_root")).isEqualTo("write failed (no root)")
        assertThat(failureText(context, " hook_absent ")).isEqualTo("write failed (LSPosed hook not active)")
    }

    @Test
    fun `an unknown, blank or missing key gives only the generic words and never the key`() {
        assertThat(failureText(context, "unmapped_key")).isEqualTo("write failed")
        assertThat(failureText(context, "apply_failed")).isEqualTo("write failed")
        assertThat(failureText(context, "")).isEqualTo("write failed")
        assertThat(failureText(context, null)).isEqualTo("write failed")
        assertThat(failureReasonRes("unmapped_key")).isEqualTo(R.string.protect_write_failed)
    }

    @Test
    fun `a held log entry says what it waited for`() {
        assertThat(outcomeNote(context, entry(ChangeOutcome.HELD, held = HeldReason.CALL_ACTIVE))).isEqualTo("held: call active")
        assertThat(outcomeNote(context, entry(ChangeOutcome.HELD, held = HeldReason.WAITING_FOR_HOOK)))
            .isEqualTo("held: LSPosed not connected")
        assertThat(outcomeNote(context, entry(ChangeOutcome.HELD, held = HeldReason.NEEDS_MODEM_RESTART)))
            .isEqualTo("held: needs a modem restart")
        assertThat(outcomeNote(context, entry(ChangeOutcome.READ_BACK))).isNull()
    }

    @Test
    fun `the log scope joins the SIM and the cause`() {
        val held = changeLogEntryOf(context, entry(ChangeOutcome.HELD, held = HeldReason.CALL_ACTIVE), "Block 2G", ZoneOffset.UTC, Locale.UK)
        assertThat(held.scope).isEqualTo("SIM 1 · held: call active")
        val failed = changeLogEntryOf(context, entry(ChangeOutcome.FAILED, failure = "unmapped_key"), "Block 2G", ZoneOffset.UTC, Locale.UK)
        assertThat(failed.scope).isEqualTo("SIM 1 · write failed")
        val applied = changeLogEntryOf(context, entry(ChangeOutcome.READ_BACK), "Block 2G", ZoneOffset.UTC, Locale.UK)
        assertThat(applied.scope).isEqualTo("SIM 1")
    }

    @Test
    fun `a level change shows the level names`() {
        val level = changeLogEntryOf(
            context,
            entry(ChangeOutcome.READ_BACK, featureId = "level", from = "watch", to = "guard"),
            "Level",
            ZoneOffset.UTC,
            Locale.UK,
        )
        assertThat(level.oldValue).isEqualTo("Detect")
        assertThat(level.newValue).isEqualTo("Prevent")
    }
}
