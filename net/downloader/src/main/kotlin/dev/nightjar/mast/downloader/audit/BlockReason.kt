package dev.nightjar.mast.downloader.audit

import java.io.IOException

/**
 * Why the request auditor blocked a request. [dbValue] is the stable text written to the
 * `blocked_reason` column of the request log. It never holds a host, a path or any value
 * from the request.
 */
public enum class BlockReason(public val dbValue: String) {
    /** The request has no [AuditTag], so no typed job built it. */
    MissingAuditTag("missing_audit_tag"),
    NotHttps("not_https"),
    UserInfo("user_info"),
    PortNotAllowed("port_not_allowed"),
    HostNotAllowed("host_not_allowed"),

    /** The path matches no template of the host for the job kind in the tag. */
    PathNotAllowed("path_not_allowed"),
    FragmentNotAllowed("fragment_not_allowed"),

    /** A query key that is not a secret key of the host, a repeated key or a key without a value. */
    QueryNotAllowed("query_not_allowed"),
    HasBody("has_body"),
    MethodNotGet("method_not_get"),
    HeaderNotAllowed("header_not_allowed"),
    HostHeaderMismatch("host_header_mismatch"),
    UserAgentChanged("user_agent_changed"),
    BadRange("bad_range"),

    /** An `If-Range` or `If-None-Match` value that is not a plain entity tag, a repeated one, or `If-Range` without a `Range`. */
    BadValidator("bad_validator"),

    /** A leak scanner failed, or the sensitive values could not be read. Unknown is not safe. */
    LeakScannerFailed("leak_scanner_failed"),

    /** A check threw an error. The request is blocked, because an unchecked request is not safe. */
    AuditFailed("audit_failed"),
    ;

    public companion object {
        /** Prefix of the reason written when a leak scanner finds something. */
        public const val LEAK_PREFIX: String = "leak:"

        /** The `blocked_reason` text for a leak scanner finding with [code]. */
        public fun leak(code: String): String = LEAK_PREFIX + code
    }
}

/**
 * The error a blocked request fails with. It is an [IOException], so the call fails and the job
 * that made it fails. The message holds only the reason code, never request data.
 */
public class RequestBlockedException(public val reason: String) : IOException("Request blocked: $reason")
