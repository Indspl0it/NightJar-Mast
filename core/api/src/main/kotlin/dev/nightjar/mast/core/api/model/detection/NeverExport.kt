package dev.nightjar.mast.core.api.model.detection

/**
 * Marks a field that must never leave the device.
 *
 * Every exporter drops a field that carries this annotation. Use it for identifiers such as the
 * home network of a SIM.
 *
 * The annotation is kept at run time. It can mark a Kotlin property (found with Kotlin
 * reflection) and a backing field (found with plain Java reflection). Mark a constructor property
 * on both targets, `@property:NeverExport @field:NeverExport`, so that every exporter finds it.
 *
 * @since apiLevel 1
 */
@MustBeDocumented
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY)
public annotation class NeverExport
