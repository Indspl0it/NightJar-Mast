package dev.nightjar.mast.app.wiring.health

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.security.MessageDigest

/** A [KeyValueStore] in the private preferences file of the app. */
class PreferencesKeyValueStore(context: Context, name: String) : KeyValueStore {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * Reads the voicemail number of the SIM in a slot from the framework and gives its hash to a
 * [VoicemailWatch]. The number itself is never stored or logged. A missing permission, a missing
 * SIM or a number that the SIM does not hold gives null (not known).
 */
class AndroidVoicemailWatch(private val context: Context, private val watch: VoicemailWatch) {

    /** Whether the voicemail number of [slot] changed lately, or null when it cannot be read. */
    fun changed(slot: Int, nowMs: Long): Boolean? {
        val subscriptionId = subscriptionOf(slot) ?: return null
        val number = try {
            context.getSystemService(TelephonyManager::class.java)
                ?.createForSubscriptionId(subscriptionId)
                ?.voiceMailNumber
        } catch (_: SecurityException) {
            null
        }
        val hash = number?.takeIf { it.isNotBlank() }?.let(::sha256)
        return watch.observe(slot, subscriptionId, hash, nowMs)
    }

    private fun subscriptionOf(slot: Int): Int? = try {
        context.getSystemService(SubscriptionManager::class.java)
            ?.getActiveSubscriptionInfoForSimSlotIndex(slot)
            ?.subscriptionId
    } catch (_: SecurityException) {
        null
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
