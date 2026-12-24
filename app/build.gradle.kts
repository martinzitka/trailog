plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

// M1 Android app. The M0 spike is gone; this is real code. Packages:
//   data/      Room persistence (raw_points, recording_sessions), PRAGMA synchronous = FULL
//   recording/ the RecordingEngine implementation, foreground service, boot recovery
//   ui/        Compose screens (M1.5): navigation scaffold, theme, formatters, Record, History;
//              the interim M1.3 harness has been replaced by the real Record screen

android {
    namespace = "io.github.martinzitka.trailog"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.martinzitka.trailog"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.0-m0"
    }

    buildTypes {
        debug {
            // A debug build and the real recording app must coexist on one device
            // (CLAUDE.md: agents throw experimental builds at the same phone).
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        // Robolectric drives real SQLite in JVM unit tests, so Room migration and recompute
        // tests run on `./gradlew check` / CI without an emulator.
        unitTests.isIncludeAndroidResources = true
    }

    androidComponents {
        // Unit tests run on the debug variant only. The Compose UI tests need the
        // `ui-test-manifest` ComponentActivity, which is `debugImplementation` by design — it
        // must never be merged into a release build — so `testReleaseUnitTest` cannot host them.
        // The two variants differ only in application id suffix and minification, so running the
        // same JVM tests twice would prove nothing anyway.
        beforeVariants(selector().withBuildType("release")) { variant ->
            variant.enableUnitTest = false
        }
    }

    lint {
        warningsAsErrors = false
        // "A newer version exists" nags — dependency freshness is Renovate's job, not the
        // build's. These would otherwise fire on every module forever.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
        // Intentional for the throwaway recording spike: a GPS tracker really does require
        // GPS; the battery-optimisation exemption is a deliberate durability requirement
        // (CLAUDE.md); backup is disabled so extraction rules are moot.
        disable += setOf("UnnecessaryRequiredFeature", "BatteryLife", "DataExtractionRules")
        // -v26 is the conventional adaptive-icon folder (AAPT requires the version
        // qualifier); the "redundant since minSdk 26" nag is cosmetic.
        disable += setOf("ObsoleteSdkInt")
        // The "N fixes" diagnostic counter in the recording notification is a live debug
        // readout, not prose that needs pluralisation. Real user-facing strings arrive in M1.5.
        disable += setOf("PluralsCandidate")
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.maplibre.android)

    // Signing in to the user's own Trailog server (ADR 0033). The client calls only the server
    // URL the user configured; the Custom Tab goes only to that server's /oidc/start.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.androidx.browser)
    // Background sync with the server (ADR 0034): network constraint, backoff, survives reboots.
    implementation(libs.androidx.work.runtime)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    // Already the project's flow-testing tool in :core; needed here because a WhileSubscribed
    // StateFlow only advances while something collects it.
    testImplementation(libs.turbine)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.androidx.work.testing)
    // Compose UI tests run as JVM unit tests under Robolectric (unitTests.isIncludeAndroidResources).
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// The Android framework jars Robolectric runs the tests against are resolved by Gradle, and
// Robolectric is put in offline mode so it never downloads anything itself.
//
// Left to itself, Robolectric fetches these jars (~170 MB each) from Maven Central at test time
// into ~/.m2, which CI does not cache — so every CI run downloaded them afresh, and Maven Central
// rate-limited it with HTTP 429, failing every Robolectric test in the run ("Failed to fetch maven
// artifact org.robolectric:android-all-instrumented"). Resolved here, they land in the Gradle
// cache that setup-gradle persists between runs, like any other dependency.
//
// One configuration per jar: both are versions of the same module, and in a single
// configuration Gradle's conflict resolution would keep only the newer one.
val robolectricSdks = listOf(libs.robolectric.sdk34, libs.robolectric.sdk35).map { sdk ->
    configurations.detachedConfiguration(dependencies.create(sdk.get())).apply {
        isTransitive = false
    }
}

val syncRobolectricSdk = tasks.register<Sync>("syncRobolectricSdk") {
    from(robolectricSdks)
    into(layout.buildDirectory.dir("robolectric-sdk"))
}

tasks.withType<Test>().configureEach {
    inputs.files(syncRobolectricSdk)
        .withPropertyName("robolectricSdk")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    systemProperty("robolectric.offline", "true")
    // Relative to the test working directory (the project directory), so the build-cache key
    // does not depend on where the checkout lives.
    systemProperty(
        "robolectric.dependency.dir",
        layout.buildDirectory.dir("robolectric-sdk").get().asFile.relativeTo(projectDir).invariantSeparatorsPath,
    )
}

// Room schema JSON is exported here and committed; migration tests validate against it and it
// records the schema history (CLAUDE.md: migrations forward-only, checked in).
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
