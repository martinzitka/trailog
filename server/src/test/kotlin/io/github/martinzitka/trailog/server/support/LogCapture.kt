package io.github.martinzitka.trailog.server.support

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * Runs [block] with a list appender on the root logger and returns every event logged meanwhile,
 * each rendered as completely as any appender could write it: logger, formatted message, MDC,
 * key-value pairs and the full throwable with its messages and causes.
 *
 * The root level is lowered to DEBUG for the duration, so a leak hidden at a level production
 * filters out is still caught. Loggers configured with their own level in logback.xml keep it.
 * Events from other threads are captured too; tests are not run in parallel.
 */
fun captureLogs(block: () -> Unit): List<String> {
    val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    val appender = ListAppender<ILoggingEvent>().apply {
        context = root.loggerContext
        start()
    }
    val previousLevel = root.level
    root.level = Level.DEBUG
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
        root.level = previousLevel
        appender.stop()
    }
    return synchronized(appender.list) { appender.list.toList() }.map { it.render() }
}

private fun ILoggingEvent.render(): String = buildString {
    append(level).append(' ').append(loggerName).append(" - ").append(formattedMessage)
    mdcPropertyMap.forEach { (k, v) -> append(" [").append(k).append('=').append(v).append(']') }
    keyValuePairs?.forEach { append(" {").append(it.key).append('=').append(it.value).append('}') }
    throwableProxy?.let { append('\n').append(ThrowableProxyUtil.asString(it)) }
}
