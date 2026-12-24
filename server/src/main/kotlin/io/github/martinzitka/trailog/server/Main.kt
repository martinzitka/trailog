package io.github.martinzitka.trailog.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.github.martinzitka.trailog.server.cli.AdminCli
import io.github.martinzitka.trailog.server.cli.Command
import io.github.martinzitka.trailog.server.cli.PasswordInput
import io.github.martinzitka.trailog.server.cli.Parsed
import io.github.martinzitka.trailog.server.cli.USAGE
import io.github.martinzitka.trailog.server.cli.parse
import io.github.martinzitka.trailog.server.config.DatabaseConfig
import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.db.Database
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    when (val parsed = parse(args.toList())) {
        is Parsed.Error -> {
            System.err.println("error: ${parsed.message}")
            System.err.println()
            System.err.println(USAGE)
            exitProcess(AdminCli.EXIT_USAGE)
        }
        is Parsed.Ok -> when (val command = parsed.command) {
            Command.Serve -> serve()
            Command.Help -> println(USAGE)
            else -> exitProcess(admin(command))
        }
    }
}

private fun serve() {
    val config = ServerConfig.fromEnvironment()
    val dataSource = Database.connect(config.database)
    Database.migrate(dataSource)
    embeddedServer(Netty, host = config.host, port = config.port) {
        trailog(config, dataSource)
    }.start(wait = true)
}

/**
 * Runs an administration command. Needs only the database settings, so it works on a host where
 * the serving configuration is incomplete. Expected failures print one line, not a stack trace.
 */
private fun admin(command: Command): Int {
    // Migration progress is noise around the command's own output (and an invite code).
    (LoggerFactory.getLogger("org.flywaydb") as? Logger)?.level = Level.WARN
    val config = try {
        DatabaseConfig.fromEnvironment().copy(maxPoolSize = 2)
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        return AdminCli.EXIT_FAILURE
    }
    val console = System.console()
    val password = if (console != null) {
        PasswordInput.console(console)
    } else {
        PasswordInput.firstLine(System.`in`.bufferedReader())
    }
    return try {
        Database.connect(config).use { dataSource ->
            Database.migrate(dataSource)
            AdminCli(dataSource, password, System.out, System.err).run(command)
        }
    } catch (e: Exception) {
        System.err.println("error: ${e.message ?: e.javaClass.simpleName}")
        AdminCli.EXIT_FAILURE
    }
}
