package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.server.auth.PasswordHasher
import io.github.martinzitka.trailog.server.auth.REFRESH_COOKIE
import io.github.martinzitka.trailog.server.auth.Role
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.assertEquals

/** A user whose password the test knows. The password is random per run, never a literal. */
class TestUser(val id: UUID, val username: String, val password: String)

class MobileTokens(val access: String, val refresh: String)

const val TEST_UA = "TrailogTest/1.0"

val testUsers = UserRepository(TestDatabase.dataSource)

private val testHasher = PasswordHasher()

fun randomPassword(): String = "pw-" + Secrets.token(18)

fun createTestUser(role: Role = Role.USER, password: String = randomPassword()): TestUser {
    val username = "u-" + UUID.randomUUID().toString().take(12)
    val user = testUsers.create(username, testHasher.hash(password), role)
    return TestUser(user.id, username, password)
}

fun json(vararg pairs: Pair<String, String>): String =
    buildJsonObject { pairs.forEach { (k, v) -> put(k, JsonPrimitive(v)) } }.toString()

suspend fun HttpResponse.jsonBody(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

suspend fun HttpClient.postJson(path: String, body: String, ua: String? = TEST_UA, bearer: String? = null): HttpResponse =
    post(path) {
        contentType(ContentType.Application.Json)
        if (ua != null) header(HttpHeaders.UserAgent, ua)
        if (bearer != null) bearerAuth(bearer)
        setBody(body)
    }

suspend fun HttpClient.login(user: TestUser, clientType: String = "mobile", ua: String = TEST_UA): HttpResponse =
    postJson("/api/v1/auth/login", json("username" to user.username, "password" to user.password, "clientType" to clientType), ua)

suspend fun HttpClient.loginMobile(user: TestUser, ua: String = TEST_UA): MobileTokens {
    val response = login(user, "mobile", ua)
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.jsonBody()
    return MobileTokens(body.str("accessToken"), body.str("refreshToken"))
}

suspend fun HttpClient.refreshMobile(refreshToken: String, ua: String = TEST_UA): HttpResponse =
    postJson("/api/v1/auth/refresh", json("refreshToken" to refreshToken), ua)

/** A successful mobile refresh. */
suspend fun HttpClient.rotate(refreshToken: String, ua: String = TEST_UA): MobileTokens {
    val response = refreshMobile(refreshToken, ua)
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.jsonBody()
    return MobileTokens(body.str("accessToken"), body.str("refreshToken"))
}

suspend fun HttpClient.me(access: String): HttpResponse = get("/api/v1/me") { bearerAuth(access) }

/** The refresh token out of a web response's `Set-Cookie`. */
fun HttpResponse.refreshCookieValue(): String? =
    headers.getAll(HttpHeaders.SetCookie)
        ?.firstOrNull { it.startsWith("$REFRESH_COOKIE=") }
        ?.substringAfter('=')
        ?.substringBefore(';')
