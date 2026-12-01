package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.dal.api.model.Plmn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.decodeHex
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Synthetic ICCIDs on the test network 001-01. They are not real SIM serial numbers. */
internal object TestIccids {
    const val FIRST: String = "89001012345678901237"
    const val SECOND: String = "89001019876543210985"
    const val THIRD: String = "89001015555444433332"
}

internal val TEST_PLMN: Plmn = Plmn("001", "01")
internal val OTHER_TEST_PLMN: Plmn = Plmn("001", "02")

/** HMAC-SHA256 with a fixed test key, in lower-case hex cut to 32 characters, like the store hasher. */
internal class TestIccidHasher : IccidHasher {
    var failure: RuntimeException? = null
    val hashedInputs: MutableList<String> = mutableListOf()

    override fun iccidHash(iccid: String): String {
        failure?.let { throw it }
        hashedInputs += iccid
        return hmacHex(iccid)
    }

    /** The [IdHash] that the collector should send for [iccid]. */
    fun idHashOf(iccid: String): IdHash = IdHash(value_ = hmacHex(Iccid.normalize(iccid)!!).decodeHex())

    private fun hmacHex(input: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(KEY, "HmacSHA256"))
        return mac.doFinal(input.encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            .substring(0, Iccid.HASH_HEX_LENGTH)
    }

    private companion object {
        val KEY: ByteArray = ByteArray(32) { (it * 7 + 3).toByte() }
    }
}

/** Fake framework: tests set [next] and call [trigger]. */
internal class FakeSimStateSource(initial: SimRead) : SimStateSource {
    @Volatile
    var next: SimRead = initial

    /** Thrown by [read] instead of returning [next] while set. */
    @Volatile
    var readFailure: RuntimeException? = null

    /** When true, [changes] reports that no listener could register, like the real source. */
    @Volatile
    var triggersUnavailable: Boolean = false

    val reads: MutableStateFlow<Int> = MutableStateFlow(0)
    private val triggers = MutableSharedFlow<SimTrigger>(extraBufferCapacity = 64)

    override fun changes(): Flow<SimTrigger> = triggers.onSubscription {
        if (triggersUnavailable) emit(SimTrigger.UNAVAILABLE)
    }

    override fun read(): SimRead {
        try {
            readFailure?.let { throw it }
            return next
        } finally {
            reads.value += 1
        }
    }

    /** Waits until the collector listens, then sends one trigger. */
    suspend fun trigger() {
        triggers.subscriptionCount.first { it > 0 }
        triggers.emit(SimTrigger.CHANGE)
    }

    /** Waits until at least [count] reads happened. */
    suspend fun awaitReads(count: Int) {
        reads.first { it >= count }
    }
}

internal fun present(
    slot: Int,
    iccid: String? = TestIccids.FIRST,
    subscriptionId: Int? = slot + 1,
    esim: Boolean = false,
    homePlmn: Plmn? = TEST_PLMN,
): SimSlotReading = SimSlotReading(slot, CardPresence.PRESENT, subscriptionId, iccid, esim, homePlmn)

internal fun absent(slot: Int): SimSlotReading = SimSlotReading(slot, CardPresence.ABSENT, null, null, false, null)

internal fun slots(vararg readings: SimSlotReading): SimRead = SimRead.Slots(readings.toList())

/** In-memory [SimIdentityStore]. Tests set [stored] before the collection starts. */
internal class FakeIdentityStore(
    @Volatile var stored: Map<Int, StoredIdentity> = emptyMap(),
) : SimIdentityStore {
    @Volatile
    var loadFailure: RuntimeException? = null

    @Volatile
    var saveFailure: RuntimeException? = null

    val saves: MutableList<Map<Int, StoredIdentity>> = mutableListOf()

    override fun load(): Map<Int, StoredIdentity> {
        loadFailure?.let { throw it }
        return stored
    }

    override fun save(identities: Map<Int, StoredIdentity>) {
        saveFailure?.let { throw it }
        saves += identities
        stored = identities
    }
}
