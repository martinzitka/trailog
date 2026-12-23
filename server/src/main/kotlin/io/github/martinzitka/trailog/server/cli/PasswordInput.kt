package io.github.martinzitka.trailog.server.cli

import java.io.BufferedReader
import java.io.Console

/**
 * Where a new password comes from. Implementations never echo it, print it or log it.
 * A problem (no input, a mismatch) is a [CliException].
 */
fun interface PasswordInput {
    fun read(): String

    companion object {
        /**
         * An interactive terminal: asks twice without echo and requires the answers to match.
         * [readSecret] is `Console::readPassword` in production; it shows its prompt and returns
         * null at end of input.
         */
        fun interactive(readSecret: (prompt: String) -> CharArray?): PasswordInput = PasswordInput {
            val first = readSecret("New password: ") ?: throw CliException("no password entered")
            val second = readSecret("Repeat password: ") ?: run {
                first.fill('\u0000')
                throw CliException("no password entered")
            }
            try {
                if (!first.contentEquals(second)) throw CliException("the passwords do not match")
                String(first)
            } finally {
                first.fill('\u0000')
                second.fill('\u0000')
            }
        }

        fun console(console: Console): PasswordInput = interactive { prompt -> console.readPassword("%s", prompt) }

        /**
         * Not a terminal (a pipe, a redirected file, `docker compose exec -T`): the first line of
         * input is the password, with its line terminator removed and nothing else.
         */
        fun firstLine(reader: BufferedReader): PasswordInput = PasswordInput {
            reader.readLine()?.takeIf { it.isNotEmpty() }
                ?: throw CliException("no password on stdin: give it as the first line")
        }
    }
}

/** A failure to report to the operator as one line, without a stack trace. */
class CliException(override val message: String) : RuntimeException(message)
