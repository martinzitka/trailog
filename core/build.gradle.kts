plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// :core is pure Kotlin/JVM. It must never depend on Android or Ktor — see CLAUDE.md.
// A test (NoPlatformLeakTest) asserts this against the actual classpath.

kotlin {
    jvmToolchain(17)
}

dependencies {
    // `api`, not `implementation`: both types appear in :core's public API — RawPoint.time and
    // RecordingSession.startTime are kotlinx.datetime.Instant, and RecordingEngine.session is a
    // kotlinx.coroutines StateFlow — so consumers (:app, :server) must see them transitively.
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.datetime)
    // The sync wire protocol (ADR 0032) is defined once, here, and shared by the phone and the
    // server. `api` because the DTOs are @Serializable and SyncJson is a public Json instance.
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}

tasks.test {
    useJUnitPlatform()
}
