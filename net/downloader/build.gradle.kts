// The only module that may hold an HTTP client.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(project(":core:api"))
    implementation(project(":core:store"))

    testImplementation(testFixtures(project(":core:store")))
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    // The instrumented test of the untagged-socket guard.
    androidTestImplementation(libs.bundles.android.instrumented.test)
}
