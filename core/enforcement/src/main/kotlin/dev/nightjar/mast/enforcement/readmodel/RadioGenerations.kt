package dev.nightjar.mast.enforcement.readmodel

import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits

/** Turns an Android allowed network types mask into the radio generations of the allowed-radio matrix. */
object RadioGenerations {
    /**
     * The generations that [mask] allows. A generation is allowed when the mask holds at least one
     * of its network types: 5G is NR, 4G is LTE or LTE carrier aggregation, 3G and 2G are the groups
     * of [NetworkTypeBits]. An empty mask allows no generation.
     */
    fun allowedBy(mask: Long): Set<RadioGeneration> {
        val allowed = LinkedHashSet<RadioGeneration>()
        if (mask and NetworkTypeBits.NR != 0L) allowed += RadioGeneration.G5
        if (mask and (NetworkTypeBits.LTE or NetworkTypeBits.LTE_CA) != 0L) allowed += RadioGeneration.G4
        if (mask and NetworkTypeBits.THREE_G != 0L) allowed += RadioGeneration.G3
        if (mask and NetworkTypeBits.TWO_G != 0L) allowed += RadioGeneration.G2
        return allowed
    }
}
