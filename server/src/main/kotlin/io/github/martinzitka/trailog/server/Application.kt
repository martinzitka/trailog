package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.auth.InviteRepository
import io.github.martinzitka.trailog.server.auth.LoginThrottle
import io.github.martinzitka.trailog.server.auth.PasswordAuth
import io.github.martinzitka.trailog.server.auth.PasswordHasher
import io.github.martinzitka.trailog.server.auth.SessionStore
import io.github.martinzitka.trailog.server.auth.TokenService
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.github.martinzitka.trailog.server.auth.authRoutes
import io.github.martinzitka.trailog.server.auth.installAuth
import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.http.healthRoutes
import io.github.martinzitka.trailog.server.http.installHttp
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import java.time.Clock
import javax.sql.DataSource

/**
 * The whole server as a Ktor module. Tests install it with a Testcontainers data source; [main]
 * installs it with the configured pool. Nothing here reads the environment.
 *
 * @param clock the time every token, session and invite is judged by. Tests move it.
 */
fun Application.trailog(
    config: ServerConfig,
    dataSource: DataSource,
    clock: Clock = Clock.systemUTC(),
    hasher: PasswordHasher = PasswordHasher(),
) {
    val users = UserRepository(dataSource)
    val sessions = SessionStore(dataSource)
    val invites = InviteRepository(dataSource)
    val tokens = TokenService(config.auth, sessions, clock)
    val passwords = PasswordAuth(dataSource, users, invites, sessions, LoginThrottle(dataSource), hasher, clock)

    installHttp(config)
    installAuth(tokens, sessions, clock)
    routing {
        healthRoutes(dataSource)
        authRoutes(config, tokens, sessions, passwords, users, invites, clock)
    }
}
