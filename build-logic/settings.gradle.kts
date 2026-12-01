// Settings of the build-logic included build, which holds the nightjar.* convention plugins.
//
// The main build includes this build twice: once for plugin resolution (pluginManagement) and once
// as a regular composite, so the root build script can put nightjar.root on its classpath by the
// coordinate "nightjar.build-logic:convention".
//
// build-logic/lint-rules is a project of the main build, not of this one. Do not include it here.

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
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
        gradlePluginPortal()
    }
    versionCatalogs {
        // The one version catalog of the repository. Convention plugins take every version from it.
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"

include(":convention")
