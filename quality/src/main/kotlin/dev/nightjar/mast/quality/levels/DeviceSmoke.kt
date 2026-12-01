package dev.nightjar.mast.quality.levels

/** Marks a short read-only test that is safe to run on the reference phone. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class DeviceSmoke
