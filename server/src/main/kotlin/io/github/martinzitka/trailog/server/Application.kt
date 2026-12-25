package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.auth.InviteRepository
import io.github.martinzitka.trailog.server.auth.LoginThrottle
import io.github.martinzitka.trailog.server.auth.PasswordAuth
import io.github.martinzitka.trailog.server.auth.PasswordHasher
import io.github.martinzitka.trailog.server.auth.SessionStore
import io.github.martinzitka.trailog.server.auth.TokenService
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.github.martinzitka.trailog.server.auth.authRoutes
import io.github.martinzitka.trailog.server.auth.installAuth
import io.github.martinzitka.trailog.server.auth.oidc.OidcLogin
import io.github.martinzitka.trailog.server.auth.oidc.OidcProvider
import io.github.martinzitka.trailog.server.auth.oidc.OidcStore
import io.github.martinzitka.trailog.server.auth.webOrigins
import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.http.healthRoutes
import io.github.martinzitka.trailog.server.http.installHttp
import io.github.martinzitka.trailog.server.sync.syncRoutes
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
    // Constructing these contacts nobody: the provider is first asked when a sign-in starts.
    val oidc = config.auth.oidc?.let {
        OidcLogin(
            config = it,
            provider = OidcProvider(it, clock),
            store = OidcStore(dataSource),
            users = users,
            dataSource = dataSource,
            publicUrl = config.auth.publicUrl,
            webOrigins = webOrigins(config),
            clock = clock,
        )
    }

    installHttp(config)
    installAuth(tokens, sessions, clock, config.trustedProxies)
    routing {
        healthRoutes(dataSource)
        authRoutes(config, tokens, sessions, passwords, users, invites, clock, oidc)
        syncRoutes(ActivityRepository(dataSource), clock)
    }
}
