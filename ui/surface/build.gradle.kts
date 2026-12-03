// Surfaces outside the app screens: the quick settings tile, the home screen widget and the
// router activity for system requests.

plugins {
    alias(libs.plugins.nightjar.android.library.compose)
    // The record and verify tasks of the widget screenshot tests.
    alias(libs.plugins.roborazzi)
}

dependencies {
    implementation(project(":ui:design"))
    implementation(project(":core:api:ui"))
    implementation(project(":core:api"))
    // The open-route intent carries the route as JSON.
    implementation(libs.kotlinx.serialization.json)
    // The home screen widget.
    implementation(libs.androidx.glance.appwidget)

    // Robolectric tests start the router activity.
    testImplementation(libs.androidx.test.core)
}
