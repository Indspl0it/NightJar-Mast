// Compose-facing contribution contracts.
//
// The main source set depends on the Compose runtime only: no Material, no foundation, no UI
// toolkit. That is why this module applies the Compose compiler directly and not the
// nightjar.android.library.compose convention plugin, which adds Material 3.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    buildFeatures {
        compose = true
    }
    // Fakes for this module's interfaces live in src/testFixtures.
    testFixtures {
        enable = true
    }
}

// Frozen API: every public declaration states its visibility.
kotlin {
    explicitApi()
}

dependencies {
    // Contributions extend Plugin and name capabilities, both from the core API.
    api(project(":core:api"))
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.runtime)

    // The fake contribution draws a tagged layout node, so the fixtures need the UI toolkit.
    testFixturesApi(project(":core:api"))
    testFixturesApi(platform(libs.androidx.compose.bom))
    testFixturesApi(libs.androidx.compose.runtime)
    testFixturesImplementation(libs.androidx.compose.ui)
    testFixturesImplementation(libs.androidx.compose.foundation)

    // Robolectric Compose tests find the tag of the fake contribution.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(platform(libs.androidx.compose.bom))
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
