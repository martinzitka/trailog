package io.github.martinzitka.trailog.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/**
 * Sent on every request. The server's refresh grace window (ADR 0029) only forgives a lost refresh
 * response when the retry carries the same user agent, so it must be stable across app restarts —
 * no random or per-install part. It names nothing about the device.
 */
internal const val USER_AGENT = "Trailog Android"

/** Lenient on read, so a newer server adding a response field does not break this app. */
internal val apiJson = Json { ignoreUnknownKeys = true }

/**
 * The production engine: OkHttp, which MapLibre already brings into the APK. Redirects are not
 * followed — an API answer that redirects elsewhere is an error, never a reason to send the same
 * request, perhaps carrying a token, to another host. TLS trust comes from the app's network
 * security config (system CAs only, no cleartext; ADR 0033).
 */
fun defaultEngine(): HttpClientEngine = OkHttp.create {
    config {
        followRedirects(false)
        followSslRedirects(false)
    }
}

/**
 * The one HTTP client configuration for talking to a Trailog server. The engine is injected so
 * tests run against Ktor's `MockEngine`.
 *
 * There is deliberately no logging plugin: request and response bodies carry tokens and, once
 * sync exists, coordinates, and CLAUDE.md keeps both out of logs.
 */
internal fun trailogHttpClient(engine: HttpClientEngine): HttpClient = HttpClient(engine) {
    expectSuccess = false
    followRedirects = false
    install(ContentNegotiation) { json(apiJson) }
    install(HttpTimeout) {
        connectTimeoutMillis = CONNECT_TIMEOUT_MS
        socketTimeoutMillis = SOCKET_TIMEOUT_MS
        requestTimeoutMillis = REQUEST_TIMEOUT_MS
    }
    install(UserAgent) { agent = USER_AGENT }
}

private const val CONNECT_TIMEOUT_MS = 10_000L

/** Longest silence on an open connection. */
private const val SOCKET_TIMEOUT_MS = 30_000L

/**
 * Whole-request ceiling. Generous because a sync upload of a long ride is a few megabytes over a
 * mobile connection; a call that needs longer can override it with Ktor's per-request `timeout {}`.
 */
private const val REQUEST_TIMEOUT_MS = 120_000L
