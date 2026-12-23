package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.support.AuthLogCapture
import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.json
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.login
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.postJson
import io.github.martinzitka.trailog.server.support.randomPassword
import io.github.martinzitka.trailog.server.support.refreshCookieValue
import io.github.martinzitka.trailog.server.support.refreshMobile
import io.github.martinzitka.trailog.server.support.rotate
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ADR 0029: no token, password, invite code or failed username is ever logged. Every auth flow
 * runs with the logs captured, collecting each secret it handles, then the log text is searched
 * for every one of them.
 */
class AuthLogScrubbingTest {
    private val webOrigin = "https://app.trailog.test"

    @Test
    fun `auth flows log no secrets`() {
        val secrets = mutableMapOf<String, String>()
        val clock = MutableClock()

        val (_, logs) = AuthLogCapture.capture {
            withServer(testConfig(corsOrigins = listOf(webOrigin)), clock) {
                // Failed sign-in: wrong password, and a username that does not exist.
                val user = createTestUser()
                val wrongPassword = randomPassword()
                secrets["wrong password"] = wrongPassword
                secrets["failed username"] = user.username
                client.postJson(
                    "/api/v1/auth/login",
                    json("username" to user.username, "password" to wrongPassword, "clientType" to "mobile"),
                )
                val ghost = "ghost-" + UUID.randomUUID().toString().take(8)
                secrets["unknown username"] = ghost
                client.postJson(
                    "/api/v1/auth/login",
                    json("username" to ghost, "password" to wrongPassword, "clientType" to "mobile"),
                )

                // Successful sign-in, mobile and web.
                secrets["password"] = user.password
                val mobile = client.loginMobile(user)
                secrets["access token"] = mobile.access
                secrets["refresh token"] = mobile.refresh
                val web = client.login(user, "web")
                secrets["web access token"] = web.jsonBody().str("accessToken")
                val cookie = web.refreshCookieValue()!!
                secrets["web refresh cookie"] = cookie

                // Refresh: mobile, web cookie, and a detected reuse.
                val next = client.rotate(mobile.refresh)
                secrets["rotated access token"] = next.access
                secrets["rotated refresh token"] = next.refresh
                val webNext = client.post("/api/v1/auth/refresh") {
                    header(HttpHeaders.Cookie, "$REFRESH_COOKIE=$cookie")
                    header(HttpHeaders.Origin, webOrigin)
                    header(CLIENT_HEADER, "web")
                }
                assertEquals(HttpStatusCode.OK, webNext.status)
                secrets["rotated web cookie"] = webNext.refreshCookieValue()!!
                clock.advance(Duration.ofMinutes(1))
                assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(mobile.refresh).status)

                // Register through an invite.
                val admin = createTestUser(Role.ADMIN)
                val adminTokens = client.loginMobile(admin)
                secrets["admin password"] = admin.password
                secrets["admin access token"] = adminTokens.access
                val code = client.postJson("/api/v1/invites", "", bearer = adminTokens.access).jsonBody().str("code")
                secrets["invite code"] = code
                val newPassword = randomPassword()
                secrets["registered password"] = newPassword
                val registered = client.postJson(
                    "/api/v1/auth/register",
                    json("inviteCode" to code, "username" to "reg-${UUID.randomUUID().toString().take(8)}", "password" to newPassword, "clientType" to "mobile"),
                )
                assertEquals(HttpStatusCode.Created, registered.status)
                val regBody = registered.jsonBody()
                secrets["registered access token"] = regBody.str("accessToken")
                secrets["registered refresh token"] = regBody.str("refreshToken")
                val badCode = Secrets.token(16)
                secrets["bad invite code"] = badCode
                client.postJson(
                    "/api/v1/auth/register",
                    json("inviteCode" to badCode, "username" to "x-${UUID.randomUUID().toString().take(6)}", "password" to randomPassword(), "clientType" to "mobile"),
                )

                // Password change, wrong and right.
                val changed = randomPassword()
                secrets["changed password"] = changed
                val wrongCurrent = randomPassword()
                secrets["wrong current password"] = wrongCurrent
                client.postJson(
                    "/api/v1/auth/password",
                    json("currentPassword" to wrongCurrent, "newPassword" to changed),
                    bearer = adminTokens.access,
                )
                val ok = client.postJson(
                    "/api/v1/auth/password",
                    json("currentPassword" to admin.password, "newPassword" to changed),
                    bearer = adminTokens.access,
                )
                assertEquals(HttpStatusCode.NoContent, ok.status)

                // Logout.
                client.postJson("/api/v1/auth/logout", json("refreshToken" to next.refresh))
            }
        }

        // The capture saw the flows (so the assertions below are not vacuous).
        assertTrue("POST /api/v1/auth/login -> 401" in logs, logs)
        assertTrue("POST /api/v1/auth/refresh -> 200" in logs, logs)
        assertTrue("reuse" in logs, logs)

        val leaked = secrets.filterValues { it in logs }.keys
        if (leaked.isNotEmpty()) fail("Logged: $leaked")
    }
}
