// Samsung Shannon backend stub: advertises no capability and emits no event.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.nightjar.hilt)
}

dependencies {
    implementation(project(":dal:api"))
    implementation(project(":contract"))
}
