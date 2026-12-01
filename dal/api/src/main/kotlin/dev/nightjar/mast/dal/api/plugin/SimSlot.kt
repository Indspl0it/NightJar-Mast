package dev.nightjar.mast.dal.api.plugin

/**
 * One SIM slot of the device, counted from zero, or [DEVICE] for device-wide data.
 *
 * Events, findings and per-SIM controls use this type, so that a slot index is never confused
 * with another integer. The index -1 ([DEVICE]) marks data and controls that apply to the whole
 * device and not to one SIM, for example airplane mode or the modem state.
 *
 * @since apiLevel 1
 */
@JvmInline
public value class SimSlot(public val index: Int) {
    init {
        require(index >= DEVICE_INDEX) { "A SIM slot index must be -1 (device-wide) or more: $index" }
    }

    /** True when this value is [DEVICE] and not one SIM slot. */
    public val isDevice: Boolean
        get() = index == DEVICE_INDEX

    public companion object {
        private const val DEVICE_INDEX: Int = -1

        /** Device-wide: the data or control applies to the whole device, not to one SIM. */
        public val DEVICE: SimSlot = SimSlot(DEVICE_INDEX)
    }
}
