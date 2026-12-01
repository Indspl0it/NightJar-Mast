// OPlus (OnePlus, OPPO) vendor code: key-log translation, RIL primitives through the hook,
// the OEM extension wiring and its Health cards (OPLUS extras, fake cells).

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.nightjar.hilt)
    alias(libs.plugins.kotlin.compose)
}

android {
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":core:api:ui"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    implementation(project(":ui:design"))
    implementation(libs.kotlinx.coroutines.core)
    // The Health card: Compose, the design kit and lifecycle-aware state collection.
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // In-memory fakes of the frozen interfaces (journal, call gate, capabilities) for unit tests.
    testImplementation(testFixtures(project(":core:api")))
    testImplementation(testFixtures(project(":dal:api")))
}
