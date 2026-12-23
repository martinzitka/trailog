package io.github.martinzitka.trailog.server.support

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * Records everything logged through the root logger while [block] runs, as the text that would
 * have been written: logger name, formatted message, and any exception's class and message.
 * Named for the auth tests so it does not collide with the sync tests' capture helper.
 */
object AuthLogCapture {
    fun <T> capture(block: () -> T): Pair<T, String> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply {
            context = root.loggerContext
            start()
        }
        root.addAppender(appender)
        try {
            val result = block()
            return result to render(appender.list.toList())
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private fun render(events: List<ILoggingEvent>): String = buildString {
        events.forEach { e ->
            append(e.level).append(' ').append(e.loggerName).append(" - ").append(e.formattedMessage).append('\n')
            e.mdcPropertyMap.forEach { (k, v) -> append("  mdc ").append(k).append('=').append(v).append('\n') }
            var t: IThrowableProxy? = e.throwableProxy
            while (t != null) {
                append("  ").append(t.className).append(": ").append(t.message).append('\n')
                t = t.cause
            }
        }
    }
}
