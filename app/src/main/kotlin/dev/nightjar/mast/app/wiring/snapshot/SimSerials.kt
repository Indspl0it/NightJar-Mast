package dev.nightjar.mast.app.wiring.snapshot

import android.content.Context
import android.telephony.SubscriptionManager
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import dev.nightjar.mast.enforcement.snapshot.SimSerialSource
import javax.inject.Provider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The SIM serial numbers for the stock snapshot, read from the subscription service.
 *
 * A serial number is passed on only as digits in one bridge request. This class never logs it and
 * never keeps it: each call reads it again from the framework.
 *
 * @param serials the serial number of each SIM slot that has a readable one. It blocks.
 * @param present the slots that hold a SIM now.
 * @param io runs [serials], which blocks.
 */
class SubscriptionSimSerialSource(
    private val serials: () -> Map<Int, String>,
    private val present: () -> List<Int>,
    private val io: CoroutineDispatcher,
) : SimSerialSource {
    override suspend fun presentSlots(): List<Int> = present().distinct().sorted()

    override suspend fun serialDigits(slot: Int): ByteArray? {
        val text = withContext(io) { serials()[slot] } ?: return null
        return digitsOf(text)
    }

    companion object {
        /** The longest serial number: 22 characters. A longer text is not a serial number. */
        private const val MAX_SERIAL_CHARS = 22

        /**
         * The serial number as ASCII digits, or null for an empty text, a text that is too long or a
         * text with a character that is not a digit. The bridge accepts digits only, so the same
         * rule holds here. The trailing `F` fill of a short serial number is cut off first.
         */
        fun digitsOf(text: String): ByteArray? {
            val trimmed = text.trimEnd('F', 'f')
            if (trimmed.isEmpty() || trimmed.length > MAX_SERIAL_CHARS) return null
            if (!trimmed.all { it in '0'..'9' }) return null
            return trimmed.toByteArray(Charsets.US_ASCII)
        }

        /**
         * The reader of the Android subscription service. Without the privileged phone-state
         * permission the framework gives no serial number: the map is empty then, and the bridge
         * reads the serial number itself where it can.
         */
        fun androidReader(context: Context): () -> Map<Int, String> = {
            val manager = context.getSystemService(SubscriptionManager::class.java)
            val out = HashMap<Int, String>()
            try {
                for (info in manager?.activeSubscriptionInfoList.orEmpty()) {
                    val serial = info.iccId
                    if (info.simSlotIndex >= 0 && !serial.isNullOrEmpty()) out[info.simSlotIndex] = serial
                }
            } catch (e: SecurityException) {
                out.clear()
            }
            out
        }
    }
}

/**
 * The SIM serial numbers for the stock snapshot, read as ICCID digits through the root binder
 * helper (the app has no privileged phone-state permission). The digits live only for one bridge
 * request: this class never logs them and never keeps them. The bridge stores only a keyed hash
 * (the SIM key). When the helper gives no ICCID, [fallback] answers.
 *
 * The invoker is a [Provider] because the invoker takes the capture gate, which is the snapshot
 * coordinator, which takes this source.
 */
class RootBinderSimSerialSource(
    private val invoker: Provider<RootBinderInvoker>,
    private val fallback: SimSerialSource,
) : SimSerialSource {
    override suspend fun presentSlots(): List<Int> = fallback.presentSlots()

    override suspend fun serialDigits(slot: Int): ByteArray? {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return null
        val result = invoker.get().call(RootBinderRequest.GetIccid(slot))
        val digits = (result as? RootBinderResult.Text)?.value?.let(SubscriptionSimSerialSource::digitsOf)
        return digits ?: fallback.serialDigits(slot)
    }
}
