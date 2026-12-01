package dev.nightjar.mast.enforcement.descriptor

import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlin.coroutines.cancellation.CancellationException

/**
 * Gives the capability state of one SIM. The app wires it to the capability registry.
 */
fun interface ActionCapabilityInputs {
    /** The state for [sim]. It may throw. The catalog then reports the state as unknown. */
    fun snapshot(sim: SimSlot): CapabilitySnapshot
}

/** The backup state of the modem settings files that an action writes. */
enum class BackupStatus {
    /** A verified backup exists. */
    PRESENT,

    /** No backup exists. */
    MISSING,

    /** The backup state could not be read. */
    UNKNOWN,
}

/**
 * Gives the backup state for an action that writes modem settings files. The app wires it to the
 * backup manifest.
 */
fun interface BackupStatusSource {
    /** The backup state of [actionId] on [sim]. It may throw. The catalog then reports [BackupStatus.UNKNOWN]. */
    fun status(actionId: String, sim: SimSlot): BackupStatus
}

/**
 * Everything the shield sheet shows for one action on one SIM.
 *
 * @property actionId The action ID.
 * @property featureId The feature that the action serves.
 * @property sim The SIM that the sheet is for.
 * @property cost The cost text and the type of cost.
 * @property revert The revert type and its text.
 * @property needsModemRestart True when a change takes effect only after a modem restart, so the
 *   sheet says "needs modem restart". True also when nobody has measured it.
 * @property risky True when a change can leave the phone without service.
 * @property minInstallLevel The lowest install level at which the action can work.
 * @property status How far the work on the action has gone.
 * @property levels The value of the action in each protection level.
 * @property availability Whether the action can run on [sim] now.
 * @property backup The backup state, only for an action that writes modem settings files.
 *   Null for every other action.
 */
data class ActionSheet(
    val actionId: String,
    val featureId: String,
    val sim: SimSlot,
    val cost: Cost,
    val revert: Revert,
    val needsModemRestart: Boolean,
    val risky: Boolean,
    val minInstallLevel: InstallLevel,
    val status: FeatureStatus,
    val levels: Presets,
    val availability: ActionAvailability,
    val backup: BackupStatus?,
)

/**
 * The loaded action descriptors, with availability and the shield sheet for each action and SIM.
 *
 * The catalog holds no mutable state. Each call reads the capability state and the backup state
 * again, so it is safe to call from any thread, and a call never sees a state older than the
 * inputs give.
 *
 * @param descriptors The descriptors from [ActionDescriptorLoader], loaded with the real action
 *   plug-ins (`load(plugins)`), so that each one has its code. Each ID must occur only one time.
 *   The loader never gives two.
 * @param inputs The capability state of each SIM.
 * @param backups The backup state of each action that writes modem settings files.
 * @throws IllegalArgumentException when two descriptors have the same ID.
 */
class ActionCatalog(
    descriptors: List<ActionDescriptor>,
    private val inputs: ActionCapabilityInputs,
    private val backups: BackupStatusSource,
) {
    private val byId: Map<String, ActionDescriptor> = descriptors.associateBy { it.id }

    init {
        require(byId.size == descriptors.size) {
            val repeated = descriptors.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys.sorted()
            "Each action ID must occur only one time. Repeated: ${repeated.joinToString()}."
        }
    }

    /** Every action ID, in ID order. */
    val actionIds: List<String> = byId.keys.sorted()

    /** The descriptor of [actionId], or null when there is none. */
    fun descriptor(actionId: String): ActionDescriptor? = byId[actionId]

    /**
     * Whether [actionId] can run on [sim] now. An unknown action ID or an unreadable capability
     * state gives [ActionAvailability.Unavailable].
     *
     * @throws CancellationException only to pass on a cancellation.
     */
    fun availability(actionId: String, sim: SimSlot): ActionAvailability {
        val descriptor = byId[actionId] ?: return ActionAvailabilityResolver.unknownAction()
        return availabilityOf(descriptor, sim)
    }

    /**
     * The shield sheet for [actionId] on [sim], or null when no descriptor has that ID.
     *
     * @throws CancellationException only to pass on a cancellation.
     */
    fun sheet(actionId: String, sim: SimSlot): ActionSheet? {
        val descriptor = byId[actionId] ?: return null
        return ActionSheet(
            actionId = descriptor.id,
            featureId = descriptor.featureId,
            sim = sim,
            cost = descriptor.cost,
            revert = descriptor.revert,
            needsModemRestart = descriptor.needsModemRestart,
            risky = descriptor.risky,
            minInstallLevel = descriptor.minInstallLevel,
            status = descriptor.status,
            levels = descriptor.levels,
            availability = availabilityOf(descriptor, sim),
            backup = if (descriptor.writesEfs2) backupOf(descriptor.id, sim) else null,
        )
    }

    private fun availabilityOf(descriptor: ActionDescriptor, sim: SimSlot): ActionAvailability {
        val snapshot = try {
            inputs.snapshot(sim)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            return ActionAvailabilityResolver.stateUnknown()
        }
        return ActionAvailabilityResolver.resolve(descriptor, snapshot)
    }

    private fun backupOf(actionId: String, sim: SimSlot): BackupStatus = try {
        backups.status(actionId, sim)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        BackupStatus.UNKNOWN
    }
}
