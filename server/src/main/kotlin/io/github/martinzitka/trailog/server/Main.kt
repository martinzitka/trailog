package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.db.Database
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty

fun main() {
    val config = ServerConfig.fromEnvironment()
    val dataSource = Database.connect(config.database)
    Database.migrate(dataSource)
    embeddedServer(Netty, host = config.host, port = config.port) {
        trailog(config, dataSource)
    }.start(wait = true)
}
