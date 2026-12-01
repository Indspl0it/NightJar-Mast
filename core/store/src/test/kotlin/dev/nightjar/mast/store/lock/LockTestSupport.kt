package dev.nightjar.mast.store.lock

/** A clock the test moves by hand. */
class FakeLockClock(var nowMillis: Long = 0L) : LockClock {
    override fun elapsedMillis(): Long = nowMillis

    fun advance(millis: Long) {
        nowMillis += millis
    }
}

/** An authenticator that returns the queued result and records each request. */
class FakeAuthenticator(var result: AuthResult = AuthResult.Success) : Authenticator {
    val requests = mutableListOf<AuthPurpose>()

    override suspend fun authenticate(purpose: AuthPurpose): AuthResult {
        requests += purpose
        return result
    }
}
