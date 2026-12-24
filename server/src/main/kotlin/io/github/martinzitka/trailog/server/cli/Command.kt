package io.github.martinzitka.trailog.server.cli

/**
 * What the server binary was asked to do. [parse] turns the command line into one of these
 * without touching the environment, the database or the terminal.
 */
sealed interface Command {
    /** Start the HTTP server. No arguments at all means this too. */
    data object Serve : Command

    data object Help : Command

    /** [noPassword] creates an account that can sign in only through an identity provider. */
    data class CreateUser(
        val username: String,
        val admin: Boolean = false,
        val displayName: String? = null,
        val noPassword: Boolean = false,
    ) : Command

    data class SetPassword(val username: String) : Command

    data class CreateInvite(val days: Int = DEFAULT_INVITE_DAYS) : Command

    data class DisableUser(val username: String) : Command

    data class EnableUser(val username: String) : Command

    /**
     * Links an identity-provider account (issuer + subject) to an existing user, so that signing
     * in through the provider reaches that account instead of creating a new one (ADR 0030).
     */
    data class LinkIdentity(val username: String, val issuer: String, val subject: String) : Command

    companion object {
        const val DEFAULT_INVITE_DAYS = 7
        const val MAX_INVITE_DAYS = 30
    }
}

/** The outcome of [parse]: a command, or a message saying what was wrong with the arguments. */
sealed interface Parsed {
    data class Ok(val command: Command) : Parsed

    data class Error(val message: String) : Parsed
}

/** Usage text, printed by `help` and after any argument error. */
val USAGE: String = """
    Usage: server [command] [options]

    Commands:
      serve
          Start the server. The default when no command is given.
      create-user --username <name> [--admin] [--display-name <name>] [--no-password]
          Create an account. The password is read from the terminal (asked twice, not
          echoed) or, when stdin is not a terminal, from the first line of stdin.
          --no-password creates an account that signs in only through an identity provider.
      set-password --username <name>
          Set a new password, read as for create-user, and sign the user out everywhere.
      create-invite [--days <1-${Command.MAX_INVITE_DAYS}>]
          Create a single-use invite code, valid for ${Command.DEFAULT_INVITE_DAYS} days unless --days says otherwise.
          The code is printed once; only its hash is stored.
      disable-user --username <name>
          Block sign-in and sign the user out everywhere.
      enable-user --username <name>
          Allow a disabled user to sign in again.
      link-identity --username <name> --issuer <url> --subject <sub>
          Let an identity-provider account sign in as this existing user. The issuer must be
          exactly TRAILOG_OIDC_ISSUER; the subject is the provider's 'sub' for that person.
      help
          Show this text.

    Every command except serve and help reads TRAILOG_DB_URL, TRAILOG_DB_USER and
    TRAILOG_DB_PASSWORD (or the *_FILE variants), applies pending migrations, and exits
    0 on success, 1 on failure and 2 on a usage error.
""".trimIndent()

/** Parses the command line. Pure: no I/O, no environment. */
fun parse(args: List<String>): Parsed {
    if (args.isEmpty()) return Parsed.Ok(Command.Serve)
    val name = args.first()
    val options = when (val o = parseOptions(args.drop(1))) {
        is OptionsResult.Error -> return Parsed.Error(o.message)
        is OptionsResult.Ok -> o.options
    }
    return try {
        Parsed.Ok(
            when (name) {
                "serve" -> options.done(Command.Serve)
                "help", "--help", "-h" -> options.done(Command.Help)
                "create-user" -> Command.CreateUser(
                    username = options.value("--username", required = true)!!,
                    admin = options.flag("--admin"),
                    displayName = options.value("--display-name"),
                    noPassword = options.flag("--no-password"),
                ).also(options::done)
                "set-password" -> Command.SetPassword(options.value("--username", required = true)!!)
                    .also(options::done)
                "create-invite" -> Command.CreateInvite(
                    days = options.value("--days")?.let(::parseDays) ?: Command.DEFAULT_INVITE_DAYS,
                ).also(options::done)
                "disable-user" -> Command.DisableUser(options.value("--username", required = true)!!)
                    .also(options::done)
                "enable-user" -> Command.EnableUser(options.value("--username", required = true)!!)
                    .also(options::done)
                "link-identity" -> Command.LinkIdentity(
                    username = options.value("--username", required = true)!!,
                    issuer = options.value("--issuer", required = true)!!,
                    subject = options.value("--subject", required = true)!!,
                ).also(options::done)
                else -> throw UsageException("unknown command: $name")
            },
        )
    } catch (e: UsageException) {
        Parsed.Error(e.message)
    }
}

private class UsageException(override val message: String) : RuntimeException(message)

private fun parseDays(value: String): Int =
    value.toIntOrNull()?.takeIf { it in 1..Command.MAX_INVITE_DAYS }
        ?: throw UsageException("--days must be a whole number from 1 to ${Command.MAX_INVITE_DAYS}")

private sealed interface OptionsResult {
    data class Ok(val options: Options) : OptionsResult

    data class Error(val message: String) : OptionsResult
}

/** Options that take a value. Anything else starting with `--` is a flag. */
private val VALUED = setOf("--username", "--display-name", "--days", "--issuer", "--subject")

private fun parseOptions(args: List<String>): OptionsResult {
    val values = mutableMapOf<String, String>()
    val flags = mutableSetOf<String>()
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        val eq = arg.indexOf('=')
        val (key, inline) = if (arg.startsWith("--") && eq > 0) arg.substring(0, eq) to arg.substring(eq + 1) else arg to null
        when {
            !key.startsWith("--") -> return OptionsResult.Error("unexpected argument: $arg")
            key in VALUED -> {
                val value = inline ?: args.getOrNull(i + 1)?.takeUnless { it.startsWith("--") }?.also { i++ }
                    ?: return OptionsResult.Error("$key needs a value")
                if (key in values) return OptionsResult.Error("$key given twice")
                values[key] = value
            }
            inline != null -> return OptionsResult.Error("$key takes no value")
            else -> if (!flags.add(key)) return OptionsResult.Error("$key given twice")
        }
        i++
    }
    return OptionsResult.Ok(Options(values, flags))
}

/** Parsed options; each command takes what it knows and [done] rejects whatever is left. */
private class Options(private val values: MutableMap<String, String>, private val flags: MutableSet<String>) {
    fun value(name: String, required: Boolean = false): String? {
        val v = values.remove(name)
        if (v == null && required) throw UsageException("$name is required")
        return v
    }

    fun flag(name: String): Boolean = flags.remove(name)

    fun done(command: Command): Command {
        val leftover = values.keys + flags
        if (leftover.isNotEmpty()) throw UsageException("unknown option: ${leftover.first()}")
        return command
    }
}
