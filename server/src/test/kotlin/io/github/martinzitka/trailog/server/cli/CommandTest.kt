package io.github.martinzitka.trailog.server.cli

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CommandTest {
    private fun ok(vararg args: String): Command = assertIs<Parsed.Ok>(parse(args.toList())).command

    private fun error(vararg args: String): String = assertIs<Parsed.Error>(parse(args.toList())).message

    @Test
    fun `no arguments and serve both start the server`() {
        assertEquals(Command.Serve, ok())
        assertEquals(Command.Serve, ok("serve"))
    }

    @Test
    fun help() {
        assertEquals(Command.Help, ok("help"))
        assertEquals(Command.Help, ok("--help"))
        assertEquals(Command.Help, ok("-h"))
    }

    @Test
    fun `create-user with every option, in any order and either value form`() {
        assertEquals(Command.CreateUser("alice"), ok("create-user", "--username", "alice"))
        assertEquals(
            Command.CreateUser("alice", admin = true, displayName = "Alice A.", noPassword = true),
            ok("create-user", "--no-password", "--display-name=Alice A.", "--admin", "--username", "alice"),
        )
    }

    @Test
    fun `the other commands`() {
        assertEquals(Command.SetPassword("bob"), ok("set-password", "--username", "bob"))
        assertEquals(Command.DisableUser("bob"), ok("disable-user", "--username=bob"))
        assertEquals(Command.EnableUser("bob"), ok("enable-user", "--username", "bob"))
        assertEquals(Command.CreateInvite(7), ok("create-invite"))
        assertEquals(Command.CreateInvite(1), ok("create-invite", "--days", "1"))
        assertEquals(Command.CreateInvite(30), ok("create-invite", "--days=30"))
        assertEquals(
            Command.LinkIdentity("bob", "https://auth.example/application/o/trailog/", "abc"),
            ok("link-identity", "--subject", "abc", "--username", "bob", "--issuer=https://auth.example/application/o/trailog/"),
        )
        assertEquals("--subject is required", error("link-identity", "--username", "bob", "--issuer", "https://a.example/"))
    }

    @Test
    fun `a required username is required`() {
        for (command in listOf("create-user", "set-password", "disable-user", "enable-user", "link-identity")) {
            assertEquals("--username is required", error(command))
        }
    }

    @Test
    fun `an option missing its value is an error, not a swallowed flag`() {
        assertEquals("--username needs a value", error("create-user", "--username"))
        assertEquals("--username needs a value", error("create-user", "--username", "--admin"))
    }

    @Test
    fun `unknown commands, options and stray arguments are errors`() {
        assertEquals("unknown command: frobnicate", error("frobnicate"))
        assertEquals("unknown option: --force", error("create-user", "--username", "a", "--force"))
        assertEquals("unknown option: --admin", error("set-password", "--username", "a", "--admin"))
        assertEquals("unknown option: --days", error("serve", "--days", "3"))
        assertEquals("unexpected argument: alice", error("create-user", "alice"))
        assertEquals("--admin takes no value", error("create-user", "--username", "a", "--admin=yes"))
        assertEquals("--username given twice", error("create-user", "--username", "a", "--username", "b"))
    }

    @Test
    fun `invite days are bounded`() {
        for (bad in listOf("0", "31", "-1", "seven")) {
            assertTrue(error("create-invite", "--days", bad).startsWith("--days must be"))
        }
    }

    @Test
    fun `usage names every command`() {
        for (name in listOf("serve", "create-user", "set-password", "create-invite", "disable-user", "enable-user", "link-identity", "help")) {
            assertTrue(name in USAGE, name)
        }
    }
}
