package dev.nightjar.mast.enforcement.actions.support

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One active trigger of a feature: the policy set the feature to on because the user marked a
 * tower as untrusted, or because the app blocks a tower that it marked from evidence. A trigger has
 * no end time: it ends when the user removes the mark, or when the app lifts its own block.
 *
 * @property id The trigger ID. Unique among the active triggers.
 * @property cellKey The canonical cell key that the trigger acts on, or null.
 */
data class ReactiveTrigger(
    val id: String,
    val cellKey: String?,
)

/**
 * The triggers that are active now. The app binds it to the untrusted tower marks of the user. A
 * reactive action reads from it the cell to act on.
 */
fun interface ReactiveTriggerSource {
    /** The active trigger of [featureId] on [sim] ([SimSlot.DEVICE] for a device-wide feature), or null. */
    fun active(featureId: String, sim: SimSlot): ReactiveTrigger?

    companion object {
        /** No trigger is ever active. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of this interface
        // inside its own companion.
        val NONE: ReactiveTriggerSource = object : ReactiveTriggerSource {
            override fun active(featureId: String, sim: SimSlot): ReactiveTrigger? = null
        }
    }
}
