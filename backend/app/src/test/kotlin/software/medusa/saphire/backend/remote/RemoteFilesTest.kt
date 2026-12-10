package software.medusa.saphire.backend.remote

import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import software.medusa.saphire.backend.agent.Tools
import software.medusa.saphire.backend.storage.Database
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore
import software.medusa.saphire.backend.storage.SyncStore
import software.medusa.saphire.backend.storage.ToolCall
import software.medusa.saphire.backend.storage.ToolCallFunction

/** The agent's `read`, `write` and `edit` tools, on a server in a container, over SFTP. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RemoteFilesTest {
  private val key = TestKey()
  private val server = TestServer(key)

  private val dataSource =
      Database.connect(Files.createTempDirectory("saphire-test").resolve("saphire.db")).also {
        Database.migrate(it)
      }

  private val store =
      ServerStore(dataSource).apply {
        add(RemoteServer("a", server.host, server.port, testUser, key.file.toString()))
      }

  private val connections =
      Connections(
          store,
          SshSettings(agentSocket = { null }, heartbeatInterval = Duration.ofSeconds(1)),
      )

  private val tools = Tools(store, connections, SyncStore(dataSource))

  @AfterAll
  fun stop() {
    connections.close()
    dataSource.close()
    server.close()
  }

  private fun call(name: String, vararg arguments: Pair<String, Any>): String {
    val json =
        arguments.joinToString(",", "{", "}") { (key, value) ->
          val encoded =
              when (value) {
                is String ->
                    "\"" +
                        value
                            .replace("\\", "\\\\")
                            .replace("\"", "\\\"")
                            .replace("\n", "\\n")
                            .replace("\r", "\\r")
                            .replace("\t", "\\t") +
                        "\""
                else -> value.toString()
              }
          "\"$key\":$encoded"
        }
    return tools.call(ToolCall("call", ToolCallFunction(name, json)))
  }

  private fun read(path: String, vararg more: Pair<String, Any>) =
      call("read", "server" to "a", "path" to path, *more)

  private fun write(path: String, content: String) =
      call("write", "server" to "a", "path" to path, "content" to content)

  private fun edit(path: String, old: String, new: String, vararg more: Pair<String, Any>) =
      call("edit", "server" to "a", "path" to path, "old_text" to old, "new_text" to new, *more)

  @Test
  fun `tells the agent of the tools, pointing it at its worktrees`() {
    val conversation = UUID.randomUUID()
    val definitions = tools.definitions(conversation).associateBy { it.function.name }

    for (name in listOf("read", "write", "edit")) {
      assertContains(
          definitions.getValue(name).function.description,
          "~/work/sessions/$conversation/",
      )
    }
    assertContains(
        definitions.getValue("exec").function.description,
        "use `read`, `write` and `edit`",
    )
  }

  @Test
  fun `writes a new file, making its directories, and reads it back`() {
    assertEquals(
        "Wrote `~/work/sessions/s1/app/src/hello.txt` on `a`, a new file of 12 bytes.",
        write("~/work/sessions/s1/app/src/hello.txt", "héllo\nworld"),
    )
    assertEquals("héllo\nworld", server.run("cat ~/work/sessions/s1/app/src/hello.txt"))

    assertEquals(
        "`work/sessions/s1/app/src/hello.txt` on `a`, all 2 lines:\n" +
            "     1\théllo\n     2\tworld\n",
        read("work/sessions/s1/app/src/hello.txt"),
    )
    assertContains(read("/home/$testUser/work/sessions/s1/app/src/hello.txt"), "     2\tworld")
  }

  @Test
  fun `overwrites a file, keeping its permissions`() {
    server.run("printf 'old text\\n' > ~/script.sh && chmod 750 ~/script.sh")

    assertEquals(
        "Wrote `~/script.sh` on `a`: 13 bytes, where it held 9 bytes.",
        write("~/script.sh", "#!/bin/sh\nok\n"),
    )
    assertEquals("#!/bin/sh\nok\n", server.run("cat ~/script.sh"))
    assertEquals("750", server.run("stat -c %a ~/script.sh").trim())
  }

  @Test
  fun `reads a long file a window at a time`() {
    server.run("seq 1 5000 > ~/numbers.txt")

    val first = read("~/numbers.txt")
    assertTrue(
        first.startsWith(
            "`~/numbers.txt` on `a`, lines 1 to 2000; more follow, of 23893 bytes in all: read " +
                "on from `offset` 2001.\n     1\t1\n"
        ),
        first,
    )
    assertTrue(first.endsWith("  2000\t2000\n"))

    assertEquals(
        "`~/numbers.txt` on `a`, lines 4999 to 5000, its last:\n  4999\t4999\n  5000\t5000\n",
        read("~/numbers.txt", "offset" to 4999),
    )
    assertEquals(
        "`~/numbers.txt` on `a`, lines 10 to 11; more follow, of 23893 bytes in all: read on " +
            "from `offset` 12.\n    10\t10\n    11\t11\n",
        read("~/numbers.txt", "offset" to 10, "limit" to 2),
    )
    assertEquals(
        "Error: `~/numbers.txt` on `a` has only 5000 lines",
        read("~/numbers.txt", "offset" to 6000),
    )
    assertEquals("Error: `offset` is a line number, from 1", read("~/numbers.txt", "offset" to 0))
  }

  @Test
  fun `cuts a long line, and stops at about 100 KB`() {
    server.run(
        "head -c 5000 /dev/zero | tr '\\0' x > ~/wide.txt; echo >> ~/wide.txt; echo end >> ~/wide.txt"
    )
    val wide = read("~/wide.txt")
    assertContains(wide, "x [… 3000 more characters]\n     2\tend\n")

    server.run(
        "for i in $(seq 1 200); do head -c 1000 /dev/zero | tr '\\0' y; echo; done > ~/big.txt"
    )
    val big = read("~/big.txt")
    assertContains(big, "lines 1 to 100; more follow")
    assertTrue(big.length in 100_000..110_000, "${big.length}")
  }

  @Test
  fun `says an empty file is empty, and lists a directory`() {
    server.run(
        "mkdir -p ~/listed/sub && : > ~/listed/empty && printf ab > ~/listed/two && ln -s two ~/listed/link"
    )

    assertEquals("`~/listed/empty` on `a` is empty.", read("~/listed/empty"))
    assertEquals(
        "`~/listed` on `a` is a directory of 4 entries:\n" +
            "empty (0 bytes)\nlink (a link)\nsub/\ntwo (2 bytes)",
        read("~/listed"),
    )
    assertEquals("`~/listed/sub` on `a` is an empty directory.", read("~/listed/sub"))
    // Read through
    assertContains(read("~/listed/link"), "     1\tab")
  }

  @Test
  fun `edits a piece of a file`() {
    server.run("printf 'one\\ntwo\\nthree\\ntwo\\n' > ~/edited.txt")

    assertEquals(
        "Error: `old_text` is in `~/edited.txt` on `a` 2 times: give more of the text around " +
            "the one to replace, or set `replace_all`",
        edit("~/edited.txt", "two", "2"),
    )
    assertEquals(
        "Replaced the text at line 3 of `~/edited.txt` on `a`.",
        edit("~/edited.txt", "three\ntwo", "three\nTWO"),
    )
    assertEquals("one\ntwo\nthree\nTWO\n", server.run("cat ~/edited.txt"))
    assertEquals(
        "Replaced the text 2 times in `~/edited.txt` on `a`, first at line 1.",
        edit("~/edited.txt", "o", "0", "replace_all" to true),
    )
    assertEquals("0ne\ntw0\nthree\nTWO\n", server.run("cat ~/edited.txt"))
    assertEquals(
        "Error: `old_text` isn't in `~/edited.txt` on `a`.",
        edit("~/edited.txt", "four", "4"),
    )
    assertEquals("Error: `old_text` is empty", edit("~/edited.txt", "", "4"))

    server.run("printf 'a\\r\\nb\\r\\n' > ~/crlf.txt")
    assertEquals(
        "Error: `old_text` isn't in `~/crlf.txt` on `a`. Its lines end in CR LF, which " +
            "`old_text`'s don't.",
        edit("~/crlf.txt", "a\nb", "c"),
    )
  }

  @Test
  fun `says plainly what it can't do`() {
    assertEquals("Error: There's nothing at `~/missing.txt` on `a`", read("~/missing.txt"))
    assertEquals(
        "Error: There's nothing at `~/missing.txt` on `a`",
        edit("~/missing.txt", "a", "b"),
    )
    assertContains(read("~/missing.txt", "limit" to "ten"), "`limit` must be a number")

    server.run("printf 'a\\0b' > ~/binary && printf '\\377\\376' > ~/latin")
    assertEquals("Error: `~/binary` holds binary data, not text", read("~/binary"))
    assertEquals("Error: `~/latin` isn't UTF-8 text", read("~/latin"))
    assertEquals("Error: `~/latin` isn't UTF-8 text", edit("~/latin", "a", "b"))

    server.runAsRoot("echo secret > /root-only.txt && chmod 600 /root-only.txt")
    assertEquals("Error: `a` denied access to `/root-only.txt`", read("/root-only.txt"))
    assertEquals("Error: `a` denied access to `/etc/hostname`", write("/etc/hostname", "x"))

    server.run("mkdir -p ~/dir")
    assertEquals("Error: `~/dir` on `a` isn't a file", write("~/dir", "x"))
    assertEquals("Error: `~/dir` on `a` isn't a file", edit("~/dir", "a", "b"))
    assertEquals("Error: `/dev/null` on `a` is neither a file nor a directory", read("/dev/null"))
    assertContains(call("read", "server" to "b", "path" to "x"), "There's no server `b`")
  }

  @Test
  fun `says so when the server offers no SFTP`() {
    val sftpServer = "/usr/lib/openssh/sftp-server"
    server.runAsRoot("mv $sftpServer $sftpServer.gone")
    try {
      assertEquals(
          "Error: `a` offers no SFTP, so its files can't be read or written this way: its SSH " +
              "server may lack an `sftp-server` program. Use exec instead.",
          read("~/anything"),
      )
      // The connection is fine for the rest
      assertEquals(
          "Exit status 0. It wrote:\nok\n",
          call("exec", "server" to "a", "command" to "echo ok"),
      )
    } finally {
      server.runAsRoot("mv $sftpServer.gone $sftpServer")
    }
    assertContains(read("~"), "is a directory of")
  }
}
