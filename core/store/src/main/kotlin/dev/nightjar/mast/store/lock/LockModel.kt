package dev.nightjar.mast.store.lock

/** How long the app may stay in the background before it locks again. */
enum class RelockDelay(val millis: Long) {
    IMMEDIATELY(0L),
    ONE_MINUTE(60_000L),
    FIVE_MINUTES(300_000L),
    ;

    companion object {
        val DEFAULT: RelockDelay = ONE_MINUTE
    }
}

/** A monotonic time source in milliseconds. Tests use a fake. */
fun interface LockClock {
    fun elapsedMillis(): Long
}

/** What the app shows. [Off] means the user has not turned app lock on. */
sealed interface LockState {
    data object Off : LockState

    /** Content stays hidden until the user authenticates. */
    data object Locked : LockState

    data object Unlocked : LockState
}

/** Operations that need an authentication no older than [AppLockManager.FRESH_AUTH_WINDOW_MILLIS]. */
enum class SensitiveOperation {
    UNREDACTED_EXPORT,
    WIPE,
    DISABLE_APP_LOCK,
}

/** Why the authenticator asks the user to authenticate. */
sealed interface AuthPurpose {
    data object Unlock : AuthPurpose

    data class Operation(val operation: SensitiveOperation) : AuthPurpose
}

sealed interface AuthResult {
    data object Success : AuthResult

    /** The user dismissed the prompt or the system cancelled it. */
    data object Cancelled : AuthResult

    /** No biometric or device credential is available. */
    data object Unavailable : AuthResult

    data object Failed : AuthResult
}

/** Asks the user to authenticate. The app shell implements it with the biometric prompt and binds it with Hilt. */
fun interface Authenticator {
    suspend fun authenticate(purpose: AuthPurpose): AuthResult
}
