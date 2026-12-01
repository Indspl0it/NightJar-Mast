package dev.nightjar.mast.hook.plugins.aosp.lpa

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import nightjar.contract.v1.Source

/**
 * The eSIM confirmation switch. Off by default: the plug-in then only reports each operation.
 * The policy snapshot reader sets it through [EsimConfirmPolicy.apply].
 */
object EsimConfirmGuard {
    @Volatile
    var confirm: Boolean = false
}

/** Reads the eSIM confirmation setting from a policy snapshot. */
object EsimConfirmPolicy {
    /**
     * True when the entry for [EsimConfirmPlugin.ID] asks for confirmation or a block. A block
     * also asks the user, because a profile operation must never be stopped without telling the
     * user. No entry, or any other mode, gives false.
     */
    fun confirmOf(snapshot: PolicySnapshot): Boolean {
        val entry = snapshot.hooks.firstOrNull { it.hook_id == EsimConfirmPlugin.ID } ?: return false
        return entry.mode == PolicySnapshot.Mode.MODE_CONFIRM || entry.mode == PolicySnapshot.Mode.MODE_BLOCK
    }

    /** Sets [EsimConfirmGuard.confirm] from [snapshot]. */
    fun apply(snapshot: PolicySnapshot) {
        EsimConfirmGuard.confirm = confirmOf(snapshot)
    }
}

/** The eSIM operations that the plug-in sees. */
enum class EsimOperation(val wire: String, val confirmKind: Int) {
    /** A profile download, with or without a switch to it afterwards. */
    DOWNLOAD("download", EsimConfirm.KIND_PROFILE_DOWNLOAD),

    /** A switch to another profile: the new profile is enabled. */
    SWITCH("switch", EsimConfirm.KIND_PROFILE_SWITCH),

    /** A switch to no profile: the active profile is disabled. Never held. */
    DISABLE("disable", 0),
}

/** What the plug-in knows about one operation when it starts. */
data class EsimRequest(
    val operation: EsimOperation,
    /** The package that the caller named. Null when not readable. */
    val callingPackage: String?,
    /** True when the request carries the user's consent from a system dialog. */
    val consent: Boolean,
    /** True when the LPA's screens are in front, false when not, null when unknown. */
    val lpaInForeground: Boolean?,
    val switchAfterDownload: Boolean,
)

/** Decisions and events of the eSIM confirmation. */
object EsimConfirm {
    /** Confirm kind of a profile download, for IHookSink.onConfirmRequest(). */
    const val KIND_PROFILE_DOWNLOAD: Int = 301

    /** Confirm kind of a profile switch. */
    const val KIND_PROFILE_SWITCH: Int = 302

    /** Generic event type of each reported operation. */
    const val EVENT_TYPE: String = "esim_operation"

    /** Generic event type of the confirmation details that the app shows. */
    const val DETAILS_TYPE: String = "esim_operation_confirm"

    const val SETTINGS_PACKAGE: String = "com.android.settings"

    /** LPA packages: Google's LPA (the only LPA on the reference phone) and the AOSP name. */
    val LPA_PACKAGES: Set<String> = setOf("com.google.android.euicc", "com.android.euicc")

    /** Longest caller package name kept in an event. */
    private const val MAX_PACKAGE_CHARS = 128

    /**
     * True when the user started the operation:
     * - the request carries the consent from a system dialog, or
     * - Settings sent it, or
     * - the LPA sent it while its screens are in front.
     * An LPA request while the LPA's screens are not in front, or when that is unknown, is not
     * user-started: the LPA also downloads and switches in the background.
     */
    fun userStarted(request: EsimRequest): Boolean = when {
        request.consent -> true
        request.callingPackage == SETTINGS_PACKAGE -> true
        request.callingPackage in LPA_PACKAGES -> request.lpaInForeground == true
        else -> false
    }

    /** True when the plug-in asks the user before the operation runs. */
    fun needsConfirmation(request: EsimRequest, confirmOn: Boolean): Boolean =
        confirmOn && request.operation != EsimOperation.DISABLE && !userStarted(request)

    /** The details that the app shows in its confirmation: operation and caller. No profile data. */
    fun details(request: EsimRequest, elapsedNanos: Long, wallMillis: Long): NormalizedEvent =
        event(DETAILS_TYPE, request, outcome = "pending", notifyUser = false, elapsedNanos, wallMillis)

    /**
     * The report of one operation. [outcome] is `observed`, `user_started`, or the confirm outcome
     * in lower case (for example `timed_out_dropped`). [notifyUser] asks the app to tell the user,
     * because the operation stopped without the user's answer.
     */
    fun event(
        type: String,
        request: EsimRequest,
        outcome: String,
        notifyUser: Boolean,
        elapsedNanos: Long,
        wallMillis: Long,
    ): NormalizedEvent {
        val fields = linkedMapOf(
            "operation" to request.operation.wire,
            "caller_package" to cleanPackage(request.callingPackage),
            "user_started" to userStarted(request).toString(),
            "switch_after_download" to request.switchAfterDownload.toString(),
            "outcome" to outcome,
            "notify_user" to notifyUser.toString(),
        )
        return NormalizedEvent(
            seq = elapsedNanos.coerceAtLeast(0),
            ts_elapsed_ns = elapsedNanos.coerceAtLeast(0),
            sim = -1,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "hook",
            ts_wall_ms = wallMillis,
            schema_minor = 1,
            generic_event = GenericEvent(type = type, fields = fields),
        )
    }

    /** A package name, or `unknown`. Characters outside a package name are dropped. */
    private fun cleanPackage(name: String?): String {
        val kept = name.orEmpty().filter { it.isLetterOrDigit() || it == '.' || it == '_' }.take(MAX_PACKAGE_CHARS)
        return kept.ifEmpty { "unknown" }
    }
}
