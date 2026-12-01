package dev.nightjar.mast.dal.api.provider.extra

import kotlin.time.Duration

/**
 * A supplementary service: call forwarding, call waiting, caller ID restriction or call barring.
 *
 * @since apiLevel 1
 */
public enum class SsService {
    /** Forward all calls. */
    CFU,

    /** Forward calls when busy. */
    CFB,

    /** Forward calls when there is no reply. */
    CFNRY,

    /** Forward calls when the phone cannot be reached. */
    CFNRC,

    /** Call waiting. */
    CW,

    /** Caller ID restriction. */
    CLIR,

    /** Bar all outgoing calls. */
    BAOC,

    /** Bar outgoing international calls. */
    BOIC,

    /** Bar all incoming calls. */
    BAIC,

    /** Bar incoming calls when roaming. */
    BICROAM,
}

/**
 * The path that reads or changes a supplementary service.
 *
 * @since apiLevel 1
 */
public enum class SsPath {
    /** A circuit-switched MMI code. */
    CS_MMI,

    /** The IMS XCAP (Ut) interface. */
    IMS_UT,
}

/**
 * The Wi-Fi calling mode.
 *
 * @since apiLevel 1
 */
public enum class VowifiMode {
    /** Wi-Fi calling is off. */
    OFF,

    /** Wi-Fi calling only on a familiar Wi-Fi network (used on at least 3 separate days). */
    TRUSTED_ONLY,

    /** Wi-Fi calling is on. */
    ON,
}

/**
 * The state of the hook module.
 *
 * @since apiLevel 1
 */
public enum class HookState {
    /** The hook module is not installed or not active. Every policy push is unsupported. */
    ABSENT,

    /** The hook module is starting. */
    LOADING,

    /** The hook module runs and applies the policy table. */
    ACTIVE,

    /** The hook module runs, but one or more hooks do not work. */
    DEGRADED,
}

/**
 * The kind of event that a hook policy controls.
 *
 * @since apiLevel 1
 */
public enum class HookPolicyKind {
    /** An eSIM profile operation. */
    ESIM,
}

/**
 * What a hook does with a matching event.
 *
 * @since apiLevel 1
 */
public enum class HookAction {
    /** Let the event through and log it. */
    ALLOW,

    /** Hold the event and ask the user. If no answer comes in time, the hook uses the table default. */
    PROMPT,

    /** Stop the event and log it. */
    BLOCK,
}

/**
 * One rule of the hook policy table.
 *
 * @property kind The kind of event that the rule controls.
 * @property match A match key for the kind, for example a command type or a code prefix. An empty
 *   key matches every event of the kind.
 * @property action What the hook does with a matching event.
 * @since apiLevel 1
 */
public data class HookPolicyRule(
    public val kind: HookPolicyKind,
    public val match: String,
    public val action: HookAction,
)

/**
 * The full policy table that the app pushes to the hook module. A push replaces the earlier table.
 *
 * The table holds the rules that the user's policy makes, and nothing else.
 *
 * @property version The table version. A higher value is a newer table. The hook acknowledges a
 *   push with this version.
 * @property rules The rules, in order. The first rule that matches an event applies.
 * @property defaultAction The action for an event that no rule matches, and for a prompt that gets
 *   no answer in time.
 * @since apiLevel 1
 */
public data class HookPolicyTable(
    public val version: Long,
    public val rules: List<HookPolicyRule>,
    public val defaultAction: HookAction,
) {
    public companion object {
        /** The byte length of an acknowledgement. */
        public const val ACK_BYTES: Int = 8

        /**
         * Encodes the acknowledged table [version] as the read-back of a successful push: 8 bytes,
         * big-endian.
         */
        public fun encodeAck(version: Long): ByteArray = ByteArray(ACK_BYTES) { i ->
            (version ushr ((ACK_BYTES - 1 - i) * 8)).toByte()
        }

        /**
         * Decodes the acknowledged table version from the read-back of a push. Returns null when
         * [readBack] is null or does not have exactly 8 bytes.
         */
        public fun decodeAck(readBack: ByteArray?): Long? {
            if (readBack == null || readBack.size != ACK_BYTES) return null
            var value = 0L
            for (b in readBack) value = (value shl 8) or (b.toLong() and 0xFF)
            return value
        }
    }
}

/**
 * A hook holds an event and asks the user what to do.
 *
 * @property requestId The request identifier. The answer names it.
 * @property kind The kind of event.
 * @property hookId The identifier of the hook that holds the event.
 * @property summary A short description for the prompt. Identifiers in it are masked.
 * @property timeout How long the hook waits for an answer. After that it applies the table default.
 * @since apiLevel 1
 */
public data class HookDecisionRequest(
    public val requestId: Long,
    public val kind: HookPolicyKind,
    public val hookId: String,
    public val summary: String,
    public val timeout: Duration,
)

/**
 * The answer to a [HookDecisionRequest].
 *
 * @since apiLevel 1
 */
public enum class HookDecision {
    /** Let the held event through. */
    ALLOW,

    /** Stop the held event. */
    BLOCK,
}

/**
 * The network that an egress rule applies to.
 *
 * @since apiLevel 1
 */
public enum class EgressNetwork {
    /** All networks. */
    ANY,

    /** Mobile data only. */
    MOBILE,

    /** Wi-Fi only. */
    WIFI,
}

/**
 * What an egress rule does with matching traffic.
 *
 * @since apiLevel 1
 */
public enum class EgressAction {
    /** Let the traffic through. */
    ALLOW,

    /** Stop the traffic. */
    BLOCK,
}

/**
 * One rule of the egress firewall.
 *
 * @property packageName The app package that the rule applies to.
 * @property network The network that the rule applies to.
 * @property action What the rule does with matching traffic.
 * @since apiLevel 1
 */
public data class EgressRule(
    public val packageName: String,
    public val network: EgressNetwork,
    public val action: EgressAction,
)

/**
 * The result of reading one device setting.
 *
 * A reader returns null instead of a result when the value is not known yet, for example before
 * the first read. Unknown never reads as an empty or default value.
 *
 * @since apiLevel 1
 */
public sealed interface DeviceReadResult<out T> {
    /**
     * The read completed.
     *
     * @property value The value as read. An empty list or map means the device has no entries.
     */
    public data class Known<out T>(public val value: T) : DeviceReadResult<T>

    /** This device or install level cannot read the setting, for example without the boot module. */
    public data object Unsupported : DeviceReadResult<Nothing>

    /**
     * The read did not complete.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     */
    public data class Failed(public val error: String) : DeviceReadResult<Nothing>
}
