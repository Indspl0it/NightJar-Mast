package dev.nightjar.mast.buildlogic.signing

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import java.util.Properties

/**
 * The four values that point at the maintainer's offline keystore. Each one comes from an
 * environment variable first, then from `local.properties` at the repository root. They are never
 * written to a log, a file or an artefact: only the names are ever printed.
 */
internal class SigningValues(
    val keystore: Provider<String>,
    val keyAlias: Provider<String>,
    val keystorePassword: Provider<String>,
    val keyPassword: Provider<String>,
) {
    /** Names of the values that are not set. Reads the values, so call it at run time or in a build script only. */
    fun missing(): List<String> = listOf(
        Entry.KEYSTORE to keystore,
        Entry.KEY_ALIAS to keyAlias,
        Entry.KEYSTORE_PASSWORD to keystorePassword,
        Entry.KEY_PASSWORD to keyPassword,
    ).filter { !it.second.isPresent }.map { it.first.environmentName }

    internal enum class Entry(val environmentName: String, val propertyName: String) {
        KEYSTORE("NJ_KEYSTORE", "nj.keystore"),
        KEY_ALIAS("NJ_KEY_ALIAS", "nj.keyAlias"),
        KEYSTORE_PASSWORD("NJ_KEYSTORE_PASSWORD", "nj.keystorePassword"),
        KEY_PASSWORD("NJ_KEY_PASSWORD", "nj.keyPassword"),
    }

    companion object {
        fun of(project: Project): SigningValues {
            val providers = project.providers
            val localProperties: Provider<Properties> = providers
                .fileContents(project.rootProject.layout.projectDirectory.file("local.properties"))
                .asText
                .map { text -> Properties().apply { load(text.reader()) } }

            fun value(entry: Entry): Provider<String> =
                providers.environmentVariable(entry.environmentName).map { it.trim() }.filter { it.isNotEmpty() }
                    .orElse(localProperties.map { (it.getProperty(entry.propertyName) ?: "").trim() }.filter { it.isNotEmpty() })

            return SigningValues(
                value(Entry.KEYSTORE),
                value(Entry.KEY_ALIAS),
                value(Entry.KEYSTORE_PASSWORD),
                value(Entry.KEY_PASSWORD),
            )
        }
    }
}
