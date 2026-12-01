// Custom Android Lint rules of NightJar Mast. Every code module reaches them through
// nightjar.lint, which adds lintChecks(project(":lint-rules")). This module is not checked by
// its own rules.

plugins {
    id("nightjar.jvm.library")
}

dependencies {
    compileOnly(libs.android.lint.api)
    testImplementation(libs.android.lint.api)
    testImplementation(libs.android.lint.checks)
    testImplementation(libs.android.lint.tests)
}

tasks.jar {
    manifest {
        attributes("Lint-Registry-v2" to "dev.nightjar.mast.lintrules.NjIssueRegistry")
    }
}
