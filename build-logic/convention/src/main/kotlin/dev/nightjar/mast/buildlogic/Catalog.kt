package dev.nightjar.mast.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependencyBundle
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.provider.Provider

/** The repository's version catalog, gradle/libs.versions.toml. Every version comes from it. */
internal val Project.libs: VersionCatalog
    get() = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")

internal fun VersionCatalog.versionOf(alias: String): String =
    findVersion(alias).orElseThrow { missing("version", alias) }.requiredVersion

internal fun VersionCatalog.intVersionOf(alias: String): Int =
    versionOf(alias).toIntOrNull() ?: throw GradleException("Catalog version \"$alias\" must be a whole number.")

internal fun VersionCatalog.library(alias: String): Provider<MinimalExternalModuleDependency> =
    findLibrary(alias).orElseThrow { missing("library", alias) }

internal fun VersionCatalog.bundle(alias: String): Provider<ExternalModuleDependencyBundle> =
    findBundle(alias).orElseThrow { missing("bundle", alias) }

internal fun VersionCatalog.pluginId(alias: String): String =
    findPlugin(alias).orElseThrow { missing("plugin", alias) }.get().pluginId

private fun missing(kind: String, alias: String) =
    GradleException("The version catalog has no $kind \"$alias\". Add it to gradle/libs.versions.toml.")
