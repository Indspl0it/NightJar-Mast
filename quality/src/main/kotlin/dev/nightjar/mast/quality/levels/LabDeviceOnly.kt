package dev.nightjar.mast.quality.levels

/**
 * Marks a test that changes device state (writes, fuzzing, reboots, network type changes).
 * It must never run on a personal phone. Use a lab device or an emulator.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class LabDeviceOnly
