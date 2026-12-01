package dev.nightjar.mast.oem.oplus.ril

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.oem.oplus.ext.OplusProfileFacts

/**
 * The OPLUS `ISubsysRadio` methods that NightJar may call, by name. The hook calls the method
 * with this name on the `ISubsysRadio/slot1` or `/slot2` service of `com.oplus.subsys`. No raw
 * binder transaction code and no OEM RIL request number is ever sent.
 *
 * @property methodName The `ISubsysRadio` method name.
 * @property capability The capability that serves the method.
 * @property isRevert True when the method undoes an earlier change and moves the modem back to
 *   its own behaviour. A revert is a change like any other: the apply path skips it while a call is active.
 *   A method that can do both (the scene mode) is a revert only for the arguments that undo
 *   ([SubsysRadioArgs.isRevert]).
 * @property isRead True when the method only reads modem state. A read changes nothing: it is
 *   never delayed by a call and never vetoed.
 */
enum class SubsysRadioMethod(
    val methodName: String,
    val capability: CapabilityId,
    val isRevert: Boolean,
    val isRead: Boolean = false,
) {
    /** Bars one cell for a time. */
    SET_BAR_CELL_OPT("setBarCellOpt", OplusRilCapabilities.FILTER_ARFCN, isRevert = false),

    /** Removes the bar of one cell. */
    RESET_BAR_CELL("resetBarCell", OplusRilCapabilities.FILTER_ARFCN, isRevert = true),

    /** Locks the modem to one cell and band. */
    LOCK_CELL_AND_BAND("lockCellAndBand", OplusRilCapabilities.LOCK_CELL, isRevert = false),

    /** Removes the cell and band lock. */
    UNLOCK_CELL_AND_BAND("unlockCellAndBand", OplusRilCapabilities.LOCK_CELL, isRevert = true),

    /**
     * Enters or exits one modem scene (`sendSceneMode(sceneId, mode)`). The subway, railway and
     * live scenes make the modem ignore network redirections to 2G and 3G. Exit (mode 0) is the
     * revert.
     */
    SEND_SCENE_MODE("sendSceneMode", OplusRilCapabilities.IGNORE_23G, isRevert = false),

    /** Reads the state of one modem scene (`getSceneMode(int[] sceneIds)`): the read-back of the scene mode. */
    GET_SCENE_MODE("getSceneMode", OplusRilCapabilities.IGNORE_23G, isRevert = false, isRead = true),
}

/** The result of a method name check against [SubsysRadioAllowList]. */
sealed interface MethodCheck {
    /** The name is on the allow-list. */
    data class Allowed(val method: SubsysRadioMethod) : MethodCheck

    /** The name is not on the allow-list. */
    data object NotAllowed : MethodCheck
}

/** The catalog capabilities of the OPLUS RIL primitives. */
object OplusRilCapabilities {
    /** The cell bar ("filter ARFCN"). */
    val FILTER_ARFCN: CapabilityId = CapabilityId("oem.ril.filter_arfcn")

    /** The cell and band lock. */
    val LOCK_CELL: CapabilityId = CapabilityId("oem.ril.lock_lte_cell")

    /** The modem setting that ignores network redirections to 2G and 3G (driven by a scene). */
    val IGNORE_23G: CapabilityId = CapabilityId("oem.redirect.ignore_23g")

    /** The pseudo-cell mode and fake base station weight. No method on this extension serves it. */
    val PSEUDO_CELL: CapabilityId = CapabilityId("oem.pseudocell.mode")
}

/** The modem scene numbers of the device profile (`oem.oplus.subsys_scenes`). */
object OplusScenes {
    /** The profile key of the scene that makes the modem ignore 2G and 3G redirections. */
    const val IGNORE_23G_REDIRECT: String = "ignore_23g_redirect"

    /** The scene mode that enters a scene. */
    const val ENTER: Int = 1

    /** The scene mode that exits a scene: the revert. */
    const val EXIT: Int = 0

    /** The scene number for the redirect skip from [facts], or null when the profile names none or it is out of range. */
    fun ignoreRedirectScene(facts: OplusProfileFacts?): Int? {
        val id = facts?.sceneIds?.get(IGNORE_23G_REDIRECT) ?: return null
        return if (id in 1L..Int.MAX_VALUE.toLong()) id.toInt() else null
    }
}

/** The by-name allow-list of the `ISubsysRadio` methods. */
object SubsysRadioAllowList {
    // Lazy, so that the enum and this object never wait for each other at class initialization.
    private val byName: Map<String, SubsysRadioMethod> by lazy {
        SubsysRadioMethod.entries.associateBy { it.methodName }
    }

    /**
     * Checks [name]. The match is exact: case, spaces and other characters must be equal, so a
     * near name never passes. A method that is not listed here is refused, so a method that writes
     * NV items, reboots the modem or changes a lock can never be called.
     */
    fun check(name: String): MethodCheck {
        val method = byName[name] ?: return MethodCheck.NotAllowed
        return MethodCheck.Allowed(method)
    }
}
