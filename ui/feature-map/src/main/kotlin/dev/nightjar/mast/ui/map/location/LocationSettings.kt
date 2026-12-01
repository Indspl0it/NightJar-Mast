package dev.nightjar.mast.ui.map.location

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** The activity of [this] context, or null. */
internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * True when Android no longer shows the location question after a refusal. The system then answers
 * a request at once and shows no dialog, so a request button does nothing. Call it only after a
 * request that ended with no permission: before the first request it is false too.
 */
internal fun locationQuestionBlocked(context: Context): Boolean {
    val activity = context.findActivity() ?: return false
    return !activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) &&
        !activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)
}

/** Opens the Android settings page of this app, where the user can allow location. */
internal fun openAppDetailsSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No settings screen on this build: the button stays.
    }
}
