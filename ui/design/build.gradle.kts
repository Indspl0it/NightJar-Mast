// Design tokens and shared components.

plugins {
    alias(libs.plugins.nightjar.android.library.compose)
    alias(libs.plugins.roborazzi)
}

android {
    testOptions {
        // Robolectric and the screenshot tests read the fonts and other resources of this module.
        unitTests.isIncludeAndroidResources = true
    }
}

android {
    // Fakes for this module's interfaces live in src/testFixtures.
    testFixtures {
        enable = true
    }
}

dependencies {
    // BackHandler closes the kit sheet on the system back gesture.
    implementation(libs.androidx.activity.compose)

    // Screenshot and accessibility harness in src/testFixtures, shared by every UI module's tests.
    testFixturesApi(project(":core:api"))
    testFixturesApi(testFixtures(project(":core:api")))
    testFixturesApi(platform(libs.androidx.compose.bom))
    // The module's own Compose dependencies are not visible to the testFixtures source set, and
    // the harness frame uses Box, background and the required size modifiers.
    testFixturesApi(libs.androidx.compose.runtime)
    testFixturesApi(libs.androidx.compose.foundation)
    testFixturesApi(libs.androidx.compose.ui)
    testFixturesApi(libs.androidx.compose.ui.graphics)
    testFixturesApi(libs.androidx.compose.ui.text)
    testFixturesApi(libs.androidx.compose.ui.test.junit4)
    testFixturesApi(libs.robolectric)
    testFixturesApi(libs.roborazzi)
    testFixturesApi(libs.roborazzi.compose)
    testFixturesApi(libs.roborazzi.junit.rule)
    testFixturesApi(libs.junit4)
    testFixturesApi(libs.truth)
}
