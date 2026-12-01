// Android Lint rule that keeps hook payload and plug-in code away from Hilt, Compose, the core
// modules and the app. The hook module reaches it through lintChecks(project(":hook:lint")).
// It runs on the build machine only and never ships in the APK.

plugins {
    alias(libs.plugins.nightjar.jvm.library)
}

dependencies {
    compileOnly(libs.android.lint.api)
    testImplementation(libs.android.lint.api)
    testImplementation(libs.android.lint.checks)
    testImplementation(libs.android.lint.tests)
}

tasks.jar {
    manifest {
        attributes("Lint-Registry-v2" to "dev.nightjar.mast.hook.lint.HookLintRegistry")
    }
}
