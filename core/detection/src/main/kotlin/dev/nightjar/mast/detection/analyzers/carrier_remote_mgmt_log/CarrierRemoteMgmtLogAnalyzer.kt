package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EgressObserved
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject

/**
 * Logs remote management by the carrier. Every row is information only (class weak, incident type
 * information only), so no row requests a notification.
 *
 * - [REASON_CONFIG_CHANGED]: the carrier configuration changed (a carrier config push session).
 *   The row keeps each changed key as a tag `carrier_remote_mgmt_log.key.<key>` (at most
 *   [MAX_KEY_TAGS], with [TAG_KEYS_CUT] when the producer had more). The values before and after
 *   stay in the event, which is the evidence of the row. A push with other changes (other keys, or
 *   the same keys with other values, for example a flag that changes back) is a new row, also
 *   within [CONFIG_WINDOW_NS].
 * - [REASON_OMA_DM]: a device management session of the carrier.
 * - [REASON_RCS_UNTRUSTED]: an RCS auto-configuration fetch that the producer does not mark as on
 *   a trusted network, while the phone roams on a foreign network or IMS runs over a Wi-Fi network
 *   that is not familiar (used on fewer than 3 separate days). When neither is known, no row.
 * - [REASON_CLEARTEXT_HTTP]: port 80 or cleartext HTTP traffic from the system UID, the radio UID
 *   or a carrier-privileged package (in any Android user). The row keeps the host. Needs the boot
 *   module for traffic data.
 * - OMA CP and visual voicemail sessions make no row: those parts are withdrawn.
 * - An unknown session kind or UID makes no row. Rows below medium confidence are not made.
 * - Repeated rows are de-duplicated by key: one configuration row per [CONFIG_WINDOW_NS], other rows
 *   one per key per [ROW_WINDOW_NS]. A time jump backwards clears this memory.
 */
class CarrierRemoteMgmtLogAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.carrier.mgmt")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(CarrierRemoteMgmtLogDescriptor.YAML) }

    override fun initialState(): ByteArray = CarrierRemoteMgmtLogState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val session = event.carrier_mgmt_session
        val egress = event.egress_observed
        val privilege = event.carrier_privilege_observed
        val ims = event.ims_status
        if (session == null && egress == null && privilege == null && ims == null) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = CarrierRemoteMgmtLogState.decode(state)
        val jumped = decoded.lastNs != Long.MIN_VALUE && now < decoded.lastNs
        val old = (if (jumped) decoded.copy(recent = emptyList()) else decoded).copy(lastNs = now)
        return when {
            session != null -> onSession(old, session, event, ctx)
            egress != null -> onEgress(old, egress, event, ctx)
            privilege != null -> {
                val name = privilege.package_.trim()
                val next = if (name.isEmpty() || name.length > CarrierRemoteMgmtLogState.MAX_TEXT_CHARS) old else old.withCarrierPackage(name)
                AnalyzerStep(next.encode())
            }
            ims != null -> AnalyzerStep(old.copy(unfamiliarWifi = unfamiliarWifi(ims)).encode())
            else -> AnalyzerStep(old.encode())
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** A tick does no work for this analyzer, so only an event can change the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onSession(old: CarrierRemoteMgmtLogState, session: CarrierMgmtSession, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val (reason, setting) = when (session.kind) {
            CarrierMgmtSession.Kind.KIND_CARRIER_CONFIG_PUSH -> REASON_CONFIG_CHANGED to SETTING_CONFIG
            CarrierMgmtSession.Kind.KIND_OMA_DM -> REASON_OMA_DM to SETTING_DM
            CarrierMgmtSession.Kind.KIND_RCS_REPROVISION -> {
                if (session.network_trusted || !untrusted(old, ctx)) return AnalyzerStep(old.encode())
                REASON_RCS_UNTRUSTED to SETTING_RCS
            }
            // OMA CP and visual voicemail are withdrawn. An unknown kind makes no row.
            else -> return AnalyzerStep(old.encode())
        }
        val window = if (reason == REASON_CONFIG_CHANGED) CONFIG_WINDOW_NS else ROW_WINDOW_NS
        val tags = if (reason == REASON_CONFIG_CHANGED) changedKeyTags(session) else emptyList()
        val key = if (tags.isEmpty()) reason else "$reason:${changeSignature(session)}"
        return row(old, reason, key, window, listOf(token(ACTOR_CARRIER), token(setting)), event, ctx, tags)
    }

    private fun onEgress(old: CarrierRemoteMgmtLogState, egress: EgressObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val http = egress.cleartext_http || (egress.port == HTTP_PORT && egress.protocol != EgressObserved.Protocol.PROTOCOL_UDP)
        if (!http || egress.uid < 0) return AnalyzerStep(old.encode())
        val packageName = egress.package_.trim()
        val actor = when (egress.uid % PER_USER_RANGE) {
            SYSTEM_APP_ID -> token(ACTOR_SYSTEM)
            RADIO_APP_ID -> token(ACTOR_RADIO)
            else -> if (packageName.isNotEmpty() && packageName in old.carrierPackages) {
                tokenOf(packageName) ?: token(ACTOR_CARRIER)
            } else {
                return AnalyzerStep(old.encode())
            }
        }
        val host = egress.host.trim().lowercase().take(MAX_HOST_CHARS)
        val key = "$REASON_CLEARTEXT_HTTP:${egress.uid}:$host"
        val args = listOf(actor, tokenOf(host) ?: token(UNKNOWN_HOST))
        return row(old, REASON_CLEARTEXT_HTTP, key, ROW_WINDOW_NS, args, event, ctx)
    }

    private fun row(
        old: CarrierRemoteMgmtLogState,
        reason: String,
        key: String,
        window: Long,
        args: List<FindingFormatArg>,
        event: NormalizedEvent,
        ctx: SimContext,
        tags: List<String> = emptyList(),
    ): AnalyzerStep {
        val confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else event.confidence
        if (AnalyzerSupport.rank(confidence) < AnalyzerSupport.RANK_MEDIUM) return AnalyzerStep(old.encode())
        val now = event.ts_elapsed_ns
        val last = old.lastRow(key)
        if (last != null && AnalyzerSupport.saturatingSub(now, last) in 0 until window) return AnalyzerStep(old.encode())
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = if (reason in LOW_REASONS) RawSeverity.LOW else RawSeverity.INFO,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.INFO_ONLY,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = confidence,
            cellKey = null,
            tsElapsedNs = now,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = args,
        )
        return AnalyzerStep(old.withRow(RecentRow(key, now)).encode(), listOf(finding))
    }

    /** The tags of the changed keys of a config push: valid keys only, bounded. */
    private fun changedKeyTags(session: CarrierMgmtSession): List<String> {
        val keys = session.config_changes.map { it.key }.filter { KEY.matches(it) }.distinct().take(MAX_KEY_TAGS)
        if (keys.isEmpty()) return emptyList()
        val cut = session.config_changes_total > keys.size || session.config_changes.size > keys.size
        return keys.map { "$ID.key.$it" } + listOfNotNull(TAG_KEYS_CUT.takeIf { cut })
    }

    /**
     * The de-duplication signature of a config push: each valid changed key with its values before
     * and after. A key that changes back (true to false, then false to true) is a new change, so it
     * gives a new signature. Values are short (flags, numbers or hash prefixes), cut to a bound.
     */
    private fun changeSignature(session: CarrierMgmtSession): Int = session.config_changes
        .filter { KEY.matches(it.key) }
        .take(MAX_KEY_TAGS)
        .joinToString("|") { "${it.key}=${it.before.take(MAX_VALUE_CHARS)}>${it.after.take(MAX_VALUE_CHARS)}" }
        .hashCode()

    /** True when the phone roams on a known foreign network or IMS runs over an unfamiliar Wi-Fi. */
    private fun untrusted(state: CarrierRemoteMgmtLogState, ctx: SimContext): Boolean =
        (ctx.roaming && ctx.servingPlmn != null) || state.unfamiliarWifi == true

    /** The Wi-Fi state of [ims]: null unless IMS is registered over Wi-Fi with a known network. */
    private fun unfamiliarWifi(ims: ImsStatus): Boolean? {
        if (!ims.registered || ims.tech != ImsStatus.Tech.TECH_IWLAN) return null
        if (ims.wifi_ssid_hash?.value_?.size?.let { it > 0 } != true) return null
        return !ims.wifi_trusted
    }

    companion object {
        const val ID: String = "carrier_remote_mgmt_log"
        const val VERSION: Int = 4
        const val REASON_CONFIG_CHANGED: String = "carrier_config_changed"
        const val REASON_OMA_DM: String = "oma_dm_session"
        const val REASON_RCS_UNTRUSTED: String = "rcs_reprovision_untrusted"
        const val REASON_CLEARTEXT_HTTP: String = "cleartext_http_system_uid"

        /** Repeated configuration change broadcasts within one minute make one row. */
        const val CONFIG_WINDOW_NS: Long = 60_000_000_000L

        /** Other rows with the same key make one row per hour. */
        const val ROW_WINDOW_NS: Long = 3_600_000_000_000L

        private val LOW_REASONS = setOf(REASON_RCS_UNTRUSTED, REASON_CLEARTEXT_HTTP)

        /** The most changed-key tags on one row. */
        const val MAX_KEY_TAGS: Int = 32

        /** The tag of a row whose producer changed more keys than the row lists. */
        const val TAG_KEYS_CUT: String = "$ID.keys_cut"

        private val KEY = Regex("[A-Za-z0-9_.]{1,96}")

        /** The longest value text kept in a change signature. */
        private const val MAX_VALUE_CHARS = 64

        private const val HTTP_PORT = 80
        private const val PER_USER_RANGE = 100_000
        private const val SYSTEM_APP_ID = 1000
        private const val RADIO_APP_ID = 1001
        private const val MAX_HOST_CHARS = 253

        const val ACTOR_CARRIER: String = "carrier"
        const val ACTOR_SYSTEM: String = "system"
        const val ACTOR_RADIO: String = "radio"
        const val SETTING_CONFIG: String = "carrier_config"
        const val SETTING_DM: String = "device_management"
        const val SETTING_RCS: String = "rcs_configuration"
        const val UNKNOWN_HOST: String = "unknown_host"

        private fun token(value: String) = FindingFormatArg.Token(value)

        /**
         * [text] as a finding token, or null when no valid token can be made. A long name keeps its
         * last dot-separated parts that fit, characters that a token cannot hold become `_`, and a
         * digit run longer than [FindingFormatArg.MAX_DIGIT_RUN] is cut.
         */
        internal fun tokenOf(text: String): FindingFormatArg.Token? {
            val clean = buildString {
                var digits = 0
                for (c in text) {
                    val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-' || c == '.'
                    val ch = if (ok) c else '_'
                    digits = if (ch in '0'..'9') digits + 1 else 0
                    if (digits <= FindingFormatArg.MAX_DIGIT_RUN) append(ch)
                }
            }.trim('.')
            if (clean.isEmpty()) return null
            var kept = clean
            if (clean.length > FindingFormatArg.MAX_TOKEN_CHARS) {
                val parts = clean.split('.').filter { it.isNotEmpty() }
                kept = parts.last().takeLast(FindingFormatArg.MAX_TOKEN_CHARS)
                for (part in parts.dropLast(1).asReversed()) {
                    val longer = "$part.$kept"
                    if (longer.length > FindingFormatArg.MAX_TOKEN_CHARS) break
                    kept = longer
                }
            }
            return try {
                FindingFormatArg.Token(kept)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
