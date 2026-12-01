package dev.nightjar.mast.ui.health.state.lsposed

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources

/** What NightJar can say about one step of the install guide. */
enum class GuideStepState {
    /** The plug-in reports, so the step is done. */
    DONE,

    /** The plug-in is starting: the step is done and the plug-in has not reported yet. */
    WAITING,

    /** The plug-in reports, but not all of it works. Check the scope list. */
    PARTLY,

    /** The plug-in does not report. NightJar cannot say which step is missing. */
    NOT_SEEN,
}

/** The four steps of the guide, in order. */
enum class GuideStep { INSTALL, ENABLE, SCOPE, RESTART }

/**
 * The state of each guide step for the plug-in state [row]. NightJar cannot look inside LSPosed, so
 * it infers each step only from whether the plug-in reports. A plug-in that reports proves that
 * LSPosed is installed, the module is enabled and the phone process is in scope, and that the
 * phone or the scoped apps restarted after that. A plug-in that does not report proves nothing:
 * every step reads "not seen", never "failed".
 */
fun guideStates(row: LsposedRowState): Map<GuideStep, GuideStepState> = when (row) {
    LsposedRowState.ACTIVE -> GuideStep.entries.associateWith { GuideStepState.DONE }
    LsposedRowState.STARTING -> mapOf(
        GuideStep.INSTALL to GuideStepState.DONE,
        GuideStep.ENABLE to GuideStepState.DONE,
        GuideStep.SCOPE to GuideStepState.DONE,
        GuideStep.RESTART to GuideStepState.WAITING,
    )
    LsposedRowState.DEGRADED -> mapOf(
        GuideStep.INSTALL to GuideStepState.DONE,
        GuideStep.ENABLE to GuideStepState.DONE,
        GuideStep.SCOPE to GuideStepState.PARTLY,
        GuideStep.RESTART to GuideStepState.DONE,
    )
    LsposedRowState.NOT_ACTIVE -> GuideStep.entries.associateWith { GuideStepState.NOT_SEEN }
}

/**
 * The scope list of the plug-in: the apps that LSPosed offers for the NightJar module. The plug-in
 * declares it in the manifest of this app as the `xposedscope` entry, so the guide reads that
 * entry and never keeps a copy. Null when this build does not hold the plug-in or the entry cannot
 * be read.
 */
fun readLsposedScope(context: Context): List<String>? =
    scopeNames(scopeResourceId(context.packageManager, context.packageName), context.resources::getStringArray)

/**
 * The resource ID that the `xposedscope` manifest entry of [packageName] holds, or null when the
 * entry is absent, is not a resource reference, or the package cannot be read.
 */
internal fun scopeResourceId(packageManager: PackageManager, packageName: String): Int? = try {
    val flags = PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
    val info = packageManager.getApplicationInfo(packageName, flags)
    // A value that is not an integer reads as 0, the same as an absent entry.
    info.metaData?.getInt(SCOPE_META_KEY, 0)?.takeIf { it != 0 }
} catch (_: PackageManager.NameNotFoundException) {
    null
}

/**
 * The package names in the string array [id], trimmed, without blanks and repeats. Null when [id]
 * is null, the array is missing, or it holds no name. [load] reads the array.
 */
internal fun scopeNames(id: Int?, load: (Int) -> Array<String>): List<String>? {
    if (id == null) return null
    val names = try {
        load(id)
    } catch (_: Resources.NotFoundException) {
        return null
    }
    return names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().takeIf { it.isNotEmpty() }
}

/** The manifest entry through which LSPosed reads the scope list of a module. */
private const val SCOPE_META_KEY = "xposedscope"

/** The package of the LSPosed manager app. */
const val LSPOSED_MANAGER_PACKAGE: String = "org.lsposed.manager"

/**
 * The intent that opens the LSPosed manager, or null when the phone has no launchable LSPosed
 * manager. A null result hides the "Open LSPosed" button: the guide then names the other way to
 * open it. The lookup needs the package entry in the manifest of this module.
 */
fun lsposedLaunchIntent(packageManager: PackageManager): Intent? =
    packageManager.getLaunchIntentForPackage(LSPOSED_MANAGER_PACKAGE)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
