pluginManagement {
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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "trailog"

// `-Ptrailog.serverOnly=true` builds only :core and :server. The server's Docker image uses it
// (server/Dockerfile): its build context holds no app/ or tools/, and its build stage has no
// Android SDK. Without the property every module is included, as always.
val serverOnly = providers.gradleProperty("trailog.serverOnly").orNull == "true"

include(":core")

// M3, the backend: sync, backup, analysis and web viewing. Depends on :core so statistics and
// parsing are never reimplemented.
include(":server")

if (!serverOnly) {
    include(":app")

    // M2.1, throwaway — see tools/sports-tracker-export/README.md. Included so `./gradlew check`
    // compiles it and runs its tests; it is deleted outright once the migration is done.
    include(":tools:sports-tracker-export")

    // M2.2, durable. The Sports Tracker migration's other half: reads the scraper's output and
    // produces a Trailog-canonical archive, parsing every track through :core's single GPX
    // implementation so no second parser can ever exist.
    include(":tools:importer")
}
