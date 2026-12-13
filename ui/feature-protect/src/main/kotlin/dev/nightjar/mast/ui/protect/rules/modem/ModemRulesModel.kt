package dev.nightjar.mast.ui.protect.rules.modem

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey

/**
 * One row on the modem rules screen.
 *
 * @property on The reported switch value. It is false unless a source reports the feature on.
 * @property restartRequired True when the change needs a modem restart.
 * @property problem Why the newest change of this setting did not apply, or null when it applied
 *   or there was no change.
 * @property saving True while the change goes to the policy.
 * @property persistentWrite True when the change writes a value that stays in the modem files (an
 *   NV item, an EFS file or a carrier configuration). Only such a change needs a backup first. A
 *   change of network selection, such as cell avoidance, does not.
 * @property current The value that is on the phone now.
 */
data class ModemRuleItem(
    val featureId: String,
    val title: StringRef,
    val summary: StringRef,
    val restartRequired: Boolean,
    val availability: ShieldAvailability,
    val on: Boolean,
    val problem: ModemRuleProblem? = null,
    val saving: Boolean = false,
    val persistentWrite: Boolean = true,
    val current: ModemRuleValue = ModemRuleValue.UNKNOWN,
)

/** Why the newest change of a modem setting did not apply. Nothing was changed in each case. */
enum class ModemRuleProblem {
    /** The phone keeps changing the setting back, so NightJar stopped setting it. */
    CHANGED_BACK,

    /** This phone has no path for the change. */
    UNSUPPORTED,

    /** A part that the change needs is not ready, for example the bridge or the device profile. */
    NOT_AVAILABLE,

    /** The value read back after the change was not the new value. */
    READBACK_MISMATCH,

    /** The change failed for another reason. */
    FAILED,

    /** The LSPosed hook that the change needs is not linked to the app yet. */
    HOOK_NOT_LINKED,
}

/** The problem that a hold shows on a modem rule row. */
fun problemOf(hold: dev.nightjar.mast.ui.protect.state.hold.ShieldHold): ModemRuleProblem = when (hold) {
    dev.nightjar.mast.ui.protect.state.hold.ShieldHold.WAITING_FOR_HOOK -> ModemRuleProblem.HOOK_NOT_LINKED
    dev.nightjar.mast.ui.protect.state.hold.ShieldHold.NOT_READY -> ModemRuleProblem.NOT_AVAILABLE
    dev.nightjar.mast.ui.protect.state.hold.ShieldHold.PAUSED_BY_GUARD -> ModemRuleProblem.CHANGED_BACK
    dev.nightjar.mast.ui.protect.state.hold.ShieldHold.UNSUPPORTED -> ModemRuleProblem.UNSUPPORTED
    // The modem undoes the value at each start: the phone changes it back.
    dev.nightjar.mast.ui.protect.state.hold.ShieldHold.MODEM_RESTORES -> ModemRuleProblem.CHANGED_BACK
}

/**
 * The problem of a journal outcome [reason] (the abort or failure text of the enforcement journal),
 * from the reason words in it. Unknown text is [ModemRuleProblem.FAILED].
 */
fun ruleProblemOf(reason: String?): ModemRuleProblem {
    val text = reason.orEmpty().lowercase()
    return PROBLEM_WORDS.firstOrNull { (words, _) -> words.any { it in text } }?.second ?: ModemRuleProblem.FAILED
}

/** The reason words in the order they are checked. The first match wins. */
private val PROBLEM_WORDS: List<Pair<List<String>, ModemRuleProblem>> = listOf(
    listOf("loop_guard", "keeps_changing") to ModemRuleProblem.CHANGED_BACK,
    listOf("readback_mismatch") to ModemRuleProblem.READBACK_MISMATCH,
    listOf("unsupported") to ModemRuleProblem.UNSUPPORTED,
    listOf("not_available") to ModemRuleProblem.NOT_AVAILABLE,
)

/**
 * The problem of each feature from the newest journal record of the feature: a record that ended
 * aborted or failed gives its problem; any other end gives none. Revert records count too, so a
 * revert that did not apply shows its reason.
 */
fun ruleProblems(records: List<JournalRecord>): Map<String, ModemRuleProblem> =
    records.groupBy { it.featureId }.mapNotNull { (featureId, list) ->
        val newest = list.maxBy { it.begunMs }
        when (newest.state) {
            JournalState.ABORTED, JournalState.FAILED -> featureId to ruleProblemOf(newest.abortReason)
            else -> null
        }
    }.toMap()

/** One backed-up partition: the newest backup of it. */
data class BackupPartition(
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val atMs: Long,
)

/** The modem backup status. */
sealed interface ModemBackup {
    /** No backup source is bound in this build. */
    data object NotAvailable : ModemBackup

    /** The backup source is loading or failed. */
    data object Unknown : ModemBackup

    /** No backup exists. */
    data object None : ModemBackup

    /**
     * Backups exist.
     *
     * @property partitions The newest backup per partition, sorted by name.
     */
    data class Present(val partitions: List<BackupPartition>) : ModemBackup {
        /** The newest backup time. */
        val latestMs: Long get() = partitions.maxOf { it.atMs }
    }
}

/** A one-line notice on the modem rules screen. Nothing was changed in each case. */
enum class ModemNotice {
    /** The modem change has no enforcement path yet. */
    CHANGE_NOT_AVAILABLE,

    /** The policy did not store the change. */
    CHANGE_NOT_SAVED,

    /** No backup runner is bound in this build, so backing up the modem has no path. */
    BACKUP_NOT_AVAILABLE,

    /** Copying backups off this phone has no path yet. */
    EXPORT_NOT_AVAILABLE,
}

/**
 * The modem rules screen state.
 *
 * @property hardening The modem hardening rows, from the descriptors in the modem hardening group.
 * @property moreShields The visible common shields that the Protect tab does not list.
 * @property backupFlowOpen True while the backup flow sheet is open. The user opens it from the header.
 * @property backupRun The state of the newest backup run in this process, or null before the first.
 * @property export The state of the newest backup copy off the phone, or null before the first.
 */
data class ModemRulesUiState(
    val loading: Boolean = true,
    val hardening: List<ModemRuleItem> = emptyList(),
    val moreShields: List<ModemRuleItem> = emptyList(),
    val backup: ModemBackup = ModemBackup.Unknown,
    val backupFlowOpen: Boolean = false,
    val notice: ModemNotice? = null,
    val backupRun: ModemBackupRun? = null,
    val export: ModemBackupExport? = null,
)

/** The newest backup per partition from [manifests], or [ModemBackup.None] when there is none. */
fun modemBackup(manifests: List<BackupManifest>): ModemBackup {
    if (manifests.isEmpty()) return ModemBackup.None
    val partitions = manifests
        .groupBy { it.partition }
        .map { (name, list) ->
            val newest = list.maxBy { it.tsMs }
            BackupPartition(name, newest.sizeBytes, newest.sha256, newest.tsMs)
        }
        .sortedBy { it.name }
    return ModemBackup.Present(partitions)
}

/**
 * Features with their one control on another screen (the attack rules, the Wi-Fi rules or the
 * shield sheet from Protect). The modem rules screen does not list them, so each control sits in
 * one place only. Every row here shows its value and opens the shield sheet, which is the one place
 * that changes it. A row that writes a persistent modem value is no exception: the backup stays
 * optional.
 */
private val OTHER_HOME: Set<String> = setOf(
    "radio_kill_switch",
    "block_3g",
    "qcom_fake_bts_barring",
    "volte_vowifi_kill",
)

/** The modem hardening rows, in shield order. */
fun hardeningItems(descriptors: List<FeatureDescriptor>, state: ProtectionState?): List<ModemRuleItem> =
    descriptors
        .filter { it.shield.group == ShieldGroup.MODEM_HARDENING && it.id !in OTHER_HOME }
        .sortedWith(compareBy({ it.shield.order }, { it.id }))
        .map { item(it, state) }

/** The visible common shields that are not among the six Protect shields, in shield order. */
fun moreShieldItems(descriptors: List<FeatureDescriptor>, state: ProtectionState?): List<ModemRuleItem> =
    descriptors
        .filter { it.shield.visible && it.shield.group == ShieldGroup.COMMON && ShieldKey.of(it.id) == null && it.id !in OTHER_HOME }
        .sortedWith(compareBy({ it.shield.order }, { it.id }))
        .map { item(it, state) }

/** The capabilities that write a value which stays in the modem files. */
private val PERSISTENT_WRITE_CAPABILITIES: Set<String> = setOf(
    "ctl.nv.write",
    "ctl.nv.delete",
    "ctl.nv.write_live",
    "ctl.backup.partitions",
    "ctl.pdc.select",
)

/** True when [descriptor] needs a capability that writes a persistent modem value. */
fun writesPersistentModemValues(descriptor: FeatureDescriptor): Boolean =
    (descriptor.requires.all + descriptor.requires.any).any { it.value in PERSISTENT_WRITE_CAPABILITIES }

private fun item(descriptor: FeatureDescriptor, state: ProtectionState?): ModemRuleItem {
    val reported = state?.shields.orEmpty().firstOrNull { it.featureId == descriptor.id && it.sim == null }
        ?: state?.shields.orEmpty().firstOrNull { it.featureId == descriptor.id }
    val availability = when {
        reported == null -> ShieldAvailability.NOT_AVAILABLE_YET
        !reported.available -> ShieldAvailability.NOT_ON_THIS_PHONE
        else -> ShieldAvailability.AVAILABLE
    }
    return ModemRuleItem(
        featureId = descriptor.id,
        title = descriptor.title,
        summary = descriptor.summary,
        restartRequired = descriptor.restartRequired,
        persistentWrite = writesPersistentModemValues(descriptor),
        availability = availability,
        on = availability == ShieldAvailability.AVAILABLE && reported?.enabled == true,
    )
}
