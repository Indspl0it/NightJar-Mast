package dev.nightjar.mast.app.wiring.bringup

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaselineStore
import dev.nightjar.mast.backend.aosp.nfw.RequestorHasher
import dev.nightjar.mast.backend.aosp.sim.SimIdentityStore
import dev.nightjar.mast.backend.aosp.sim.StoredIdentity
import dev.nightjar.mast.core.api.security.IdHasher
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.decodeHex
import java.io.File
import java.io.IOException
import javax.inject.Singleton

/**
 * Keeps the slot identities of the SIM change collector in one private text file, so a SIM swapped
 * while the app was off is reported on the first read. The file holds only keyed hashes, never a
 * raw ICCID, and lives in the no-backup folder: it belongs to this install.
 *
 * One line per slot: `slot|present|hash|subscription|esim|mcc|mnc`, empty fields for unknown
 * values. [load] skips a line it cannot read and keeps at most [MAX_SLOTS] slots. [save] writes a
 * temporary file and then renames it, so a crash never leaves a half-written file.
 */
class FileSimIdentityStore(private val file: File) : SimIdentityStore {
    override fun load(): Map<Int, StoredIdentity> {
        if (!file.isFile) return emptyMap()
        val out = LinkedHashMap<Int, StoredIdentity>()
        file.bufferedReader().useLines { lines ->
            for (line in lines.take(MAX_SLOTS * 2)) {
                val parsed = parse(line) ?: continue
                if (out.size >= MAX_SLOTS && parsed.first !in out) continue
                out[parsed.first] = parsed.second
            }
        }
        return out
    }

    override fun save(identities: Map<Int, StoredIdentity>) {
        val text = identities.entries
            .filter { it.key in 0 until MAX_SLOTS }
            .sortedBy { it.key }
            .joinToString(separator = "") { (slot, id) -> format(slot, id) + "\n" }
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException("cannot create folder")
        val temp = File(file.path + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(file)) {
            temp.delete()
            throw IOException("cannot replace the identity file")
        }
    }

    companion object {
        const val FILE_NAME: String = "sim_identities.txt"
        const val MAX_SLOTS: Int = 8
        private const val FIELDS = 7
        private val HEX = Regex("[0-9a-f]{32}")

        /** One line for [slot]. */
        fun format(slot: Int, id: StoredIdentity): String = listOf(
            slot.toString(),
            if (id.present) "1" else "0",
            id.iccidHash?.value_?.hex().orEmpty(),
            id.subscriptionId?.toString().orEmpty(),
            if (id.esim) "1" else "0",
            id.homePlmn?.mcc.orEmpty(),
            id.homePlmn?.mnc.orEmpty(),
        ).joinToString("|")

        /** The slot and identity of one line, or null when the line is not valid. */
        fun parse(line: String): Pair<Int, StoredIdentity>? {
            val parts = line.trim().split('|')
            if (parts.size != FIELDS) return null
            val slot = parts[0].toIntOrNull()?.takeIf { it in 0 until MAX_SLOTS } ?: return null
            val present = when (parts[1]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            val hash = when {
                parts[2].isEmpty() -> null
                HEX.matches(parts[2]) -> IdHash(value_ = parts[2].decodeHex())
                else -> return null
            }
            val subscription = if (parts[3].isEmpty()) null else parts[3].toIntOrNull() ?: return null
            val esim = parts[4] == "1"
            val plmn = if (parts[5].isEmpty() && parts[6].isEmpty()) {
                null
            } else {
                runCatching { Plmn(parts[5], parts[6]) }.getOrNull() ?: return null
            }
            return slot to StoredIdentity(present, hash, subscription, esim, plmn)
        }
    }
}

/**
 * The inputs of the framework backend that the app gives:
 * - the slot identity store, in the no-backup folder,
 * - the carrier config baseline store, in the no-backup folder,
 * - the location requestor hasher, on the one identifier hasher of the app (keyed with the
 *   install salt). It throws while the salt cannot be read; the collector then sends no hash.
 */
@Module
@InstallIn(SingletonComponent::class)
object AospBackendInputsModule {
    @Provides
    @Singleton
    fun simIdentityStore(@ApplicationContext context: Context): SimIdentityStore =
        FileSimIdentityStore(File(context.noBackupFilesDir, FileSimIdentityStore.FILE_NAME))

    @Provides
    @Singleton
    fun carrierConfigBaselineStore(@ApplicationContext context: Context): CarrierConfigBaselineStore =
        FileCarrierConfigBaselineStore(File(context.noBackupFilesDir, FileCarrierConfigBaselineStore.FILE_NAME))

    @Provides
    @Singleton
    fun requestorHasher(salt: SaltProvider): RequestorHasher {
        val hasher = IdHasher(salt)
        return RequestorHasher { requestor -> hasher.hashHex(requestor) }
    }
}
