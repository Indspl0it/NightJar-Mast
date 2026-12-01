// NightJar Mast Gradle settings.
//
// This file declares every Gradle project of the repository. It is frozen: modules are added or
// removed only through a dedicated contract-change task. All versions live in
// gradle/libs.versions.toml.

pluginManagement {
    // Convention plugins (nightjar.*) come from the build-logic included build. It is included as
    // soon as it exists, so the root build files can be checked before the plugins are written.
    if (file("build-logic/settings.gradle.kts").isFile) {
        includeBuild("build-logic")
    }
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Lets Gradle provision the JDK toolchain the convention plugins ask for.
    // Settings plugins cannot read the version catalog; keep this equal to "foojayResolver" there.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

// Included a second time as a regular composite build, so the root build script can put the
// nightjar.root plugin on its classpath by coordinate. build-logic/convention must therefore
// declare group "nightjar.build-logic" (see build.gradle.kts).
if (file("build-logic/settings.gradle.kts").isFile) {
    includeBuild("build-logic")
}

rootProject.name = "NightJar-Mast"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

// Every project, with its folder relative to the repository root.
val nightjarProjects: Map<String, String> = linkedMapOf(
    // App shell
    ":app" to "app",
    // Frozen contracts and interfaces
    ":contract" to "contract",
    ":core:api" to "core/api",
    ":core:api:ui" to "core/api/ui",
    ":dal:api" to "dal/api",
    // Core runtime
    ":core:context" to "core/context",
    ":core:detection" to "core/detection",
    ":core:baseline" to "core/baseline",
    ":core:correlation" to "core/correlation",
    ":core:policy" to "core/policy",
    ":core:enforcement" to "core/enforcement",
    ":core:alerts" to "core/alerts",
    ":core:recorder" to "core/recorder",
    ":core:store" to "core/store",
    // Quality: debug tooling, shared test harness, static checks
    ":quality" to "quality",
    ":quality:tests" to "quality/tests",
    ":quality:static" to "quality/static",
    // Device abstraction layer and vendor backends
    ":dal:registry" to "dal/registry",
    ":backend:qualcomm" to "backend/qualcomm",
    ":backend:aosp" to "backend/aosp",
    ":backend:iradio3" to "backend/iradio3",
    ":backend:samsung" to "backend/samsung",
    ":backend:mediatek" to "backend/mediatek",
    ":backend:bridgeclient" to "backend/bridgeclient",
    // Root bridge: Kotlin launcher and packaging of the Rust binary (the Rust workspace shares the folder)
    ":bridge" to "bridge",
    ":oem:oplus" to "oem/oplus",
    // LSPosed module
    ":hook" to "hook",
    ":hook:ksp" to "hook/ksp",
    ":hook:lint" to "hook/lint",
    // Boot module (shell scripts and files, no Kotlin). The release workflow runs :module:zip.
    ":module" to "module",
    // The only module allowed an HTTP client
    ":net:downloader" to "net/downloader",
    // Device profiles and replay harness
    ":profiles" to "profiles",
    ":replay" to "replay",
    // User interface
    ":ui:design" to "ui/design",
    ":ui:surface" to "ui/surface",
    ":ui:feature-onboarding" to "ui/feature-onboarding",
    ":ui:feature-status" to "ui/feature-status",
    ":ui:feature-timeline" to "ui/feature-timeline",
    ":ui:feature-map" to "ui/feature-map",
    ":ui:feature-protect" to "ui/feature-protect",
    ":ui:feature-incident" to "ui/feature-incident",
    ":ui:feature-health" to "ui/feature-health",
    ":ui:feature-settings" to "ui/feature-settings",
    ":ui:feature-research" to "ui/feature-research",
    // Compile-only stubs for hidden Android APIs and the Xposed API
    ":hiddenapi-stubs" to "hiddenapi-stubs",
    ":xposed-stubs" to "xposed-stubs",
    // Custom Android Lint rules (module dependency, colour literal, HTTP client placement).
    // build-logic/lint-rules is a project of this main build, not of the build-logic build:
    // build-logic/settings.gradle.kts must not include it.
    ":lint-rules" to "build-logic/lint-rules",
)

nightjarProjects.forEach { (path, dir) ->
    val projectDir = file(dir)
    // A missing folder must fail configuration, so a typo cannot hide a module.
    include(path)
    project(path).projectDir = projectDir
}
