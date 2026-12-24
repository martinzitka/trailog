package io.github.martinzitka.trailog.server.auth

import com.auth0.jwt.JWT
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.TestUser
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.json
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.login
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.me
import io.github.martinzitka.trailog.server.support.postJson
import io.github.martinzitka.trailog.server.support.randomPassword
import io.github.martinzitka.trailog.server.support.refreshMobile
import io.github.martinzitka.trailog.server.support.rotate
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.testUsers
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Cross-tenant access is a data breach, not a bug (CLAUDE.md). Two users, A and B: every
 * endpoint is attempted with B's credentials against A's resources, and must fail without
 * touching A.
 */
class CrossTenantAuthTest {
    private fun sid(access: String): String = JWT.decode(access).getClaim("sid").asString()
    private fun sub(access: String): String = JWT.decode(access).subject

    @Test
    fun `GET me returns the caller and nothing of anyone else`() = withServer {
        val a = createTestUser()
        val b = createTestUser()
        val aTokens = client.loginMobile(a)
        val bTokens = client.loginMobile(b)
        val bMe = client.me(bTokens.access).bodyAsText()
        assertTrue(b.id.toString() in bMe)
        assertFalse(a.id.toString() in bMe || a.username in bMe)
        val aMe = client.me(aTokens.access).bodyAsText()
        assertFalse(b.id.toString() in aMe || b.username in aMe)
    }

    @Test
    fun `GET sessions lists only the caller's sessions`() = withServer {
        val a = client.loginMobile(createTestUser())
        val b = client.loginMobile(createTestUser())
        val list = client.get("/api/v1/auth/sessions") { bearerAuth(b.access) }.bodyAsText()
        assertTrue(sid(b.access) in list)
        assertFalse(sid(a.access) in list)
    }

    @Test
    fun `DELETE another user's session is 404 and their session keeps working`() = withServer {
        val a = client.loginMobile(createTestUser())
        val b = client.loginMobile(createTestUser())
        val attempt = client.delete("/api/v1/auth/sessions/${sid(a.access)}") { bearerAuth(b.access) }
        assertEquals(HttpStatusCode.NotFound, attempt.status)
        assertEquals("""{"error":"not_found"}""", attempt.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.me(a.access).status)
        assertEquals(HttpStatusCode.OK, client.refreshMobile(a.refresh).status)
    }

    @Test
    fun `refresh with B's token yields B's session only and leaves A's family untouched`() = withServer {
        val aUser = createTestUser()
        val bUser = createTestUser()
        val a = client.loginMobile(aUser)
        val b = client.loginMobile(bUser)
        val bNext = client.rotate(b.refresh)
        assertEquals(bUser.id.toString(), sub(bNext.access))
        assertEquals(sid(b.access), sid(bNext.access))
        // A's token was not marked used by B's refresh: it rotates normally.
        val aNext = client.rotate(a.refresh)
        assertEquals(aUser.id.toString(), sub(aNext.access))
    }

    @Test
    fun `logout with B's refresh token does not end A's session`() = withServer {
        val a = client.loginMobile(createTestUser())
        val b = client.loginMobile(createTestUser())
        client.postJson("/api/v1/auth/logout", json("refreshToken" to b.refresh))
        assertEquals(HttpStatusCode.Unauthorized, client.me(b.access).status)
        assertEquals(HttpStatusCode.OK, client.me(a.access).status)
        assertEquals(HttpStatusCode.OK, client.refreshMobile(a.refresh).status)
    }

    @Test
    fun `password change by B touches neither A's password nor A's sessions`() = withServer {
        val aUser = createTestUser()
        val bUser = createTestUser()
        val a = client.loginMobile(aUser)
        val b = client.loginMobile(bUser)
        // B even supplies A's current password: the change still applies to B, and fails.
        val r = client.postJson(
            "/api/v1/auth/password",
            json("currentPassword" to aUser.password, "newPassword" to randomPassword()),
            bearer = b.access,
        )
        assertEquals(HttpStatusCode.Forbidden, r.status)
        val ok = client.postJson(
            "/api/v1/auth/password",
            json("currentPassword" to bUser.password, "newPassword" to randomPassword()),
            bearer = b.access,
        )
        assertEquals(HttpStatusCode.NoContent, ok.status)
        assertEquals(HttpStatusCode.OK, client.me(a.access).status)
        assertEquals(HttpStatusCode.OK, client.login(aUser).status)
    }

    @Test
    fun `login with B's password for A's username fails`() = withServer {
        val aUser = createTestUser()
        val bUser = createTestUser()
        val r = client.login(TestUser(aUser.id, aUser.username, bUser.password))
        assertEquals(HttpStatusCode.Unauthorized, r.status)
    }

    @Test
    fun `register cannot take over an existing account`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val aUser = createTestUser()
        val code = client.postJson("/api/v1/invites", "", bearer = admin.access).jsonBody().str("code")
        val r = client.postJson(
            "/api/v1/auth/register",
            json("inviteCode" to code, "username" to aUser.username, "password" to randomPassword(), "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertEquals(HttpStatusCode.OK, client.login(aUser).status)
    }

    @Test
    fun `a non-admin cannot create invites`() = withServer {
        val b = client.loginMobile(createTestUser())
        val r = client.postJson("/api/v1/invites", "", bearer = b.access)
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertEquals("""{"error":"forbidden"}""", r.bodyAsText())
    }

    @Test
    fun `a non-admin cannot list invites`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val inviteId = client.postJson("/api/v1/invites", "", bearer = admin.access).jsonBody().str("id")
        val b = client.loginMobile(createTestUser())
        val r = client.get("/api/v1/invites") { bearerAuth(b.access) }
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertFalse(inviteId in r.bodyAsText())
    }

    @Test
    fun `a non-admin cannot revoke an admin's invite`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val invite = client.postJson("/api/v1/invites", "", bearer = admin.access).jsonBody()
        val b = client.loginMobile(createTestUser())
        val r = client.delete("/api/v1/invites/${invite.str("id")}") { bearerAuth(b.access) }
        assertEquals(HttpStatusCode.Forbidden, r.status)
        val list = client.get("/api/v1/invites") { bearerAuth(admin.access) }.bodyAsText()
        assertTrue(invite.str("id") in list)
    }

    @Test
    fun `a demoted admin loses invite access on the next request`() = withServer {
        val adminUser = createTestUser(Role.ADMIN)
        val admin = client.loginMobile(adminUser)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/invites") { bearerAuth(admin.access) }.status)
        TestDatabase.dataSource.connection.use { c ->
            c.prepareStatement("UPDATE users SET role = 'user' WHERE id = ?").use {
                it.setObject(1, adminUser.id)
                it.executeUpdate()
            }
        }
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/invites") { bearerAuth(admin.access) }.status)
        assertEquals("user", client.me(admin.access).jsonBody().str("role"))
        assertTrue(testUsers.findById(adminUser.id)!!.role == Role.USER)
    }
}
