package dev.nightjar.mast.backend.aosp.sim

import dev.nightjar.mast.backend.aosp.inputs.FrameworkInputs
import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * Reads the subscription table of the telephony provider (`content://telephony/siminfo`) as root.
 * The app binds it to its root shell. [read] gives the output of
 * `content query --uri content://telephony/siminfo --projection <columns>`, or null when root is
 * not granted or the query failed. It can block; the collector calls it on the IO dispatcher.
 */
fun interface SimInfoRootReader {
    fun read(projection: String): String?
}

/**
 * Publishes the eSIM profiles that are added to or deleted from the eUICC, with their profile
 * class (operational, test or provisioning).
 *
 * Android shows downloaded profiles that are not enabled, and the profile class, only to privileged
 * apps. The subscription table of the telephony provider has one row for each profile that the
 * eUICC holds, also a disabled one, with its class, so a root read of that table shows both.
 *
 * - First read: a baseline. Each embedded profile with the test or provisioning class gives an
 *   "eSIM profile added" event, so a test profile that was on the phone before is reported once
 *   per app start (the detector keeps what it already reported).
 * - Later reads: a new embedded row gives "eSIM profile added", a row that is gone gives "eSIM
 *   profile deleted", and a row whose class changes to test or provisioning (the class is often
 *   written after the download) gives "eSIM profile added" again.
 * - The SIM of an event is the slot of the profile when it is enabled; else the slot of an enabled
 *   profile on the same eUICC; else -1 (device), because Android does not tell the slot of an eUICC
 *   with no enabled profile.
 * - The ICCID is hashed with the keyed hash, and the card ID (the EID of the eUICC) is used only
 *   to match profiles to their eUICC in memory: neither leaves the collector.
 * - Enable and disable are not published here: the SIM-change collector already publishes them.
 *
 * Reads: at start and after each subscription change ([triggers]). There is no timer. Triggers that come during a read are merged into one next read. A failed read (no
 * root, query error) keeps the last known table and changes nothing.
 */
class EsimProfileCollector internal constructor(
    private val reader: SimInfoRootReader?,
    private val hasher: IccidHasher,
    private val stamper: EventStamper,
    private val triggers: () -> Flow<Unit>,
    private val ioDispatcher: CoroutineDispatcher,
    private val euiccEnabled: () -> Boolean,
) {
    /** One embedded profile row. [cardId] stays in memory only. */
    internal data class Profile(
        val subId: Int,
        val iccid: String?,
        val slot: Int,
        val profileClass: SimChanged.ProfileClass,
        val cardId: String?,
    )

    private enum class LastRead { NONE, OK, FAILED }

    private val lastRead = AtomicReference(LastRead.NONE)

    /**
     * The eSIM profile capability: unavailable without an enabled eUICC manager; available after a
     * root read of the table worked; degraded before that or when it fails (the SIM-change collector
     * still publishes enable and disable).
     */
    fun probe(): Map<CapabilityId, Availability> {
        val status = when {
            !euiccEnabled() -> AvailabilityStatus.UNAVAILABLE
            reader != null && lastRead.get() == LastRead.OK -> AvailabilityStatus.AVAILABLE
            else -> AvailabilityStatus.DEGRADED
        }
        return mapOf(FrameworkInputs.ESIM_PROFILES to FrameworkInputs.probed(FrameworkInputs.ESIM_PROFILES, status))
    }

    /** The events. Cold; without a reader it publishes nothing. */
    fun events(): Flow<NormalizedEvent> = channelFlow {
        val root = reader ?: return@channelFlow
        val wake = Channel<Unit>(Channel.CONFLATED)
        wake.trySend(Unit)
        launch {
            try {
                triggers().collect { wake.trySend(Unit) }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // No trigger source: only the read at start runs.
            }
        }
        var known: Map<Int, Profile>? = null
        while (true) {
            wake.receive()
            val rows = read(root)
            if (rows == null) {
                lastRead.set(LastRead.FAILED)
                continue
            }
            lastRead.set(LastRead.OK)
            for (change in changes(known, rows)) send(eventOf(change.first, change.second, rows))
            known = rows
        }
    }

    private suspend fun read(root: SimInfoRootReader): Map<Int, Profile>? {
        val output = try {
            withTimeoutOrNull(READ_TIMEOUT_MS) { withContext(ioDispatcher) { root.read(PROJECTION) } }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        } ?: return null
        return parse(output)
    }

    private fun eventOf(profile: Profile, change: SimChanged.Change, all: Map<Int, Profile>): NormalizedEvent =
        stamper.envelope(slotOf(profile, all)).copy(
            sim_changed = SimChanged(
                change = change,
                iccid_hash = Iccid.hash(hasher, profile.iccid),
                esim = true,
                profile_class = profile.profileClass,
            ),
        )

    internal companion object {
        /** The longest wait for one root read. */
        const val READ_TIMEOUT_MS: Long = 15_000L

        /** The columns read from the table. */
        const val PROJECTION: String = "_id:icc_id:sim_id:is_embedded:profile_class:card_id"

        /** The most rows taken from one read. More profiles than any eUICC holds. */
        const val MAX_ROWS: Int = 64

        private const val DEVICE_SIM: Int = -1
        private const val MAX_SLOT: Int = 7

        /** `SubscriptionManager.PROFILE_CLASS_*` values in the table. */
        private const val CLASS_TESTING: Int = 0
        private const val CLASS_PROVISIONING: Int = 1
        private const val CLASS_OPERATIONAL: Int = 2

        private val FIELD = Regex("""(\w+)=([^,]*)""")

        /** The profile class of a table value. Unset and unknown values are unspecified. */
        fun classOf(value: Int?): SimChanged.ProfileClass = when (value) {
            CLASS_TESTING -> SimChanged.ProfileClass.PROFILE_CLASS_TEST
            CLASS_PROVISIONING -> SimChanged.ProfileClass.PROFILE_CLASS_PROVISIONING
            CLASS_OPERATIONAL -> SimChanged.ProfileClass.PROFILE_CLASS_OPERATIONAL
            else -> SimChanged.ProfileClass.PROFILE_CLASS_UNSPECIFIED
        }

        /**
         * The embedded profiles in the output of a `content query`, by subscription ID. Lines that
         * are not rows, rows without a valid ID and physical SIM rows are skipped. Null when the
         * output has no row line at all and is not the "No result found." answer, so an error text
         * is a failed read, not an empty table.
         */
        fun parse(output: String): Map<Int, Profile>? {
            val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val rows = lines.filter { it.startsWith("Row:") }
            if (rows.isEmpty()) return if (lines.any { it.startsWith("No result found") }) emptyMap() else null
            val out = LinkedHashMap<Int, Profile>()
            for (line in rows.take(MAX_ROWS)) {
                val fields = FIELD.findAll(line).associate { it.groupValues[1] to it.groupValues[2].trim() }
                val id = fields["_id"]?.toIntOrNull() ?: continue
                if (fields["is_embedded"]?.toIntOrNull() != 1) continue
                val slot = fields["sim_id"]?.toIntOrNull()?.takeIf { it in 0..MAX_SLOT } ?: DEVICE_SIM
                out[id] = Profile(
                    subId = id,
                    iccid = fields["icc_id"]?.takeIf { it.isNotEmpty() && it != "NULL" },
                    slot = slot,
                    profileClass = classOf(fields["profile_class"]?.toIntOrNull()),
                    cardId = fields["card_id"]?.takeIf { it.isNotEmpty() && it != "NULL" },
                )
            }
            return out
        }

        private fun SimChanged.ProfileClass.notOperational(): Boolean =
            this == SimChanged.ProfileClass.PROFILE_CLASS_TEST || this == SimChanged.ProfileClass.PROFILE_CLASS_PROVISIONING

        /** The profile changes from [before] (null: the first read) to [now], in subscription order. */
        fun changes(before: Map<Int, Profile>?, now: Map<Int, Profile>): List<Pair<Profile, SimChanged.Change>> {
            if (before == null) {
                return now.values.filter { it.profileClass.notOperational() }
                    .sortedBy { it.subId }
                    .map { it to SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED }
            }
            val out = ArrayList<Pair<Profile, SimChanged.Change>>()
            for (profile in now.values.sortedBy { it.subId }) {
                val old = before[profile.subId]
                val added = old == null || (profile.profileClass != old.profileClass && profile.profileClass.notOperational())
                if (added) out += profile to SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED
            }
            for (gone in before.values.filter { it.subId !in now }.sortedBy { it.subId }) {
                out += gone to SimChanged.Change.CHANGE_ESIM_PROFILE_DELETED
            }
            return out
        }

        /** The slot of [profile]: its own, else that of an enabled profile on the same eUICC, else -1. */
        fun slotOf(profile: Profile, all: Map<Int, Profile>): Int {
            if (profile.slot != DEVICE_SIM) return profile.slot
            val card = profile.cardId ?: return DEVICE_SIM
            return all.values.firstOrNull { it.cardId == card && it.slot != DEVICE_SIM }?.slot ?: DEVICE_SIM
        }
    }
}
