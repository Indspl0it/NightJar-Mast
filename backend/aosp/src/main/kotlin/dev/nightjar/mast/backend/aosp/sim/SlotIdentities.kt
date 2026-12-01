package dev.nightjar.mast.backend.aosp.sim

/**
 * The identity of one slot reading, with the raw ICCID replaced by its keyed hash. Only present
 * cards are hashed. When the hasher fails, the hash is null and the raw value is never kept.
 */
internal fun slotIdentityOf(reading: SimSlotReading, hasher: IccidHasher): SlotIdentity {
    val present = reading.presence == CardPresence.PRESENT
    return SlotIdentity(
        slot = reading.slot,
        presence = reading.presence,
        subscriptionId = reading.subscriptionId,
        iccidHash = if (present) Iccid.hash(hasher, reading.iccid) else null,
        esim = reading.esim,
        homePlmn = reading.homePlmn,
    )
}
