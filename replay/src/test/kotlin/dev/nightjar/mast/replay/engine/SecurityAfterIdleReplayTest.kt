package dev.nightjar.mast.replay.engine

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

/**
 * Replays the security-after-idle fixtures through the full pipeline (context enrichment, then the
 * shipped IMEI-before-security analyzer).
 *
 * The NAS security context of a 4G or 5G phone survives an RRC connection release. After idle the
 * next connection runs only an access-stratum security mode command. An identity request after that
 * command is protected and must give no finding. Before any security mode command of the new
 * connection, only the message header can show protection; a request with none (for example from
 * a fake cell after idle reselection) still gives the finding. A new attach after idle starts
 * without security, so an IMEI request before its security mode command also gives the finding.
 */
class SecurityAfterIdleReplayTest {
    private val engine = ReplayEngine(appParts())

    private suspend fun findingsOf(name: String): List<String> {
        val file = File(DIR, "$name.events.jsonl")
        val result = engine.run(NdjsonEventSource({ file.reader(Charsets.UTF_8) }, fixtureLines), only(DETECTOR))
        assertThat(result.stats.eventsUndecodable).isEqualTo(0L)
        assertThat(result.stats.eventsReplayed).isGreaterThan(0L)
        return result.signalKeys()
    }

    @Test
    fun `an identity request after idle and after the access-stratum command gives no finding`() = runTest {
        assertThat(findingsOf("idle-reconnect-access-stratum-only")).isEmpty()
    }

    @Test
    fun `a plain IMEI request after idle reselection and before any security gives the finding`() = runTest {
        assertThat(findingsOf("idle-reselection-plain-imei-request")).containsExactly(PRE_SECURITY)
    }

    @Test
    fun `an IMEI request after a new attach and before security gives the finding`() = runTest {
        assertThat(findingsOf("new-attach-imei-before-security")).containsExactly(PRE_SECURITY)
    }

    private companion object {
        const val DETECTOR = "imei_before_security"
        const val PRE_SECURITY = "$DETECTOR.imei_requested_pre_security"
        val DIR = File("src/test/resources/fixtures/security_idle")
    }
}
