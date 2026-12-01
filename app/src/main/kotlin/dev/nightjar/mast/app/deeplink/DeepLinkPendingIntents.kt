package dev.nightjar.mast.app.deeplink

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * The pending intents of the entry points: notifications, notification actions, the quick
 * settings tile and the widget. Each one targets the entry alias in this package, which is not
 * exported, so only this app can open an entry.
 */
object DeepLinkPendingIntents {
    /** The explicit intent of [entry] for this app. */
    fun intent(context: Context, entry: DeepLinkEntry): Intent {
        val intent = Intent().setComponent(ComponentName(context.packageName, DeepLinkEntries.ALIAS))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return DeepLinkEntries.write(entry, intent)
    }

    /**
     * The immutable pending intent of [entry]. The data URI of each entry differs, so two entries
     * never replace each other; the same entry updates its earlier pending intent.
     */
    fun activity(context: Context, entry: DeepLinkEntry): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        intent(context, entry),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
