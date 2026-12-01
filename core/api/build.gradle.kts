// Frozen core interfaces and their in-memory fakes.
// Plain Kotlin/JVM. The convention plugin turns on explicit API mode for this module.

plugins {
    alias(libs.plugins.nightjar.jvm.library)
    alias(libs.plugins.kotlin.serialization)
    // Fakes for the frozen interfaces live in src/testFixtures.
    `java-test-fixtures`
}

dependencies {
    // Consumers of the core interfaces see the contract messages and the capability types.
    api(project(":contract"))
    api(project(":dal:api"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.core)
    // Injection annotations only. Hilt modules that bind plug-ins live in the modules that contribute them.
    api(libs.javax.inject)
    // Analyzer descriptors are YAML.
    implementation(libs.kaml)

    testFixturesApi(libs.kotlinx.coroutines.core)
    // The fixture reader and writer: YAML through the kaml node API, JSON through kotlinx.serialization.
    testFixturesImplementation(libs.kaml)
    testFixturesImplementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlinx.serialization.json)
}
