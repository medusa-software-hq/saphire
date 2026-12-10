package software.medusa.saphire.backend.remote

import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.TestInstance
import software.medusa.saphire.backend.agent.Cancellation
import software.medusa.saphire.backend.agent.RemoteTools
import software.medusa.saphire.backend.agent.Tools
import software.medusa.saphire.backend.storage.Database
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore
import software.medusa.saphire.backend.storage.SyncStore
import software.medusa.saphire.backend.storage.ToolCall
import software.medusa.saphire.backend.storage.ToolCallFunction

private val timeout: Duration = Duration.ofSeconds(30)

/** Saphire's connections to two servers in containers, A and B, which can't reach each other. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RemoteServersTest {
  private val key = TestKey()
  private val a = TestServer(key)
  private val b = TestServer(key)

  private val dataSource =
      Database.connect(Files.createTempDirectory("saphire-test").resolve("saphire.db")).also {
        Database.migrate(it)
      }

  private val store =
      ServerStore(dataSource).apply {
        add(RemoteServer("a", a.host, a.port, testUser, key.file.toString()))
        add(RemoteServer("b", b.host, b.port, testUser, key.file.toString()))
      }

  private val syncs = SyncStore(dataSource)

  private val connections =
      Connections(
          store,
          SshSettings(agentSocket = { null }, heartbeatInterval = Duration.ofSeconds(1)),
      )

  @AfterAll
  fun stop() {
    connections.close()
    dataSource.close()
    a.close()
    b.close()
  }

  private fun exec(server: String, command: String) =
      connections.exec(server, command, timeout, Cancellation())

  private fun sync(repo: String, from: String = "a", to: String = "b") =
      connections.gitSync(from, to, repo, Cancellation())

  /** The refs of [repo] on [server], each with its object. */
  private fun refs(server: TestServer, repo: String): Map<String, String> =
      server
          .run("git -C ~/work/repos/$repo for-each-ref --format='%(refname) %(objectname)'")
          .lines()
          .filter { it.isNotBlank() }
          .associate { it.substringBefore(' ') to it.substringAfter(' ') }

  private fun commit(server: TestServer, repo: String, branch: String, file: String) {
    server.run(
        "cd ~/work/repos/$repo && git switch -q $branch 2>/dev/null || git switch -q -c $branch; " +
            "echo $file > $file && git add $file && " +
            "git -c user.name=Dev -c user.email=dev@example.com commit -q -m $file"
    )
  }

  @Test
  fun `runs a command, giving its output and exit status`() {
    val result = exec("a", "echo out; echo err >&2; whoami; exit 3")

    assertEquals("out\nerr\n$testUser\n", result.output)
    assertEquals(3, result.exitStatus)
    assertEquals(false, result.timedOut)
    assertEquals(ConnectionState.Status.CONNECTED, connections.state("a").status)
    // Kept, the first time
    assertNotNull(store.server("a")?.hostKey)
  }

  @Test
  fun `gives a command no input, and stops it when it takes too long`() {
    assertEquals(0, exec("a", "cat").exitStatus)

    val result =
        connections.exec("a", "echo started; sleep 30", Duration.ofSeconds(1), Cancellation())
    assertTrue(result.timedOut)
    assertNull(result.exitStatus)
    assertEquals("started\n", result.output)
  }

  @Test
  fun `keeps the start and the end of a long output`() {
    val result = exec("a", "seq 1 100000")

    assertTrue(result.output.startsWith("1\n2\n3\n"))
    assertTrue(result.output.endsWith("99999\n100000\n"))
    assertContains(result.output, "bytes left out")
  }

  @Test
  fun `goes through each step of connecting, telling of each`() {
    store.add(RemoteServer("steps", a.host, a.port, testUser, key.file.toString()))
    val steps = java.util.concurrent.CopyOnWriteArrayList<ConnectionState>()
    connections.onChange { if (it == "steps") steps += connections.state(it) }

    connections.session("steps")
    connections.disconnect("steps")

    assertEquals(
        listOf("CONNECTING", "EXCHANGING_KEYS", "SIGNING_IN", "CONNECTED", "DISCONNECTED"),
        steps.map { it.status.name },
    )
    val signingIn = steps[2]
    assertEquals(1, signingIn.attempt)
    assertEquals(3, signingIn.attempts)
    assertTrue(signingIn.deadline!! > signingIn.since)
    store.delete("steps")
  }

  @Test
  fun `stops connecting when the user cancels`() {
    java.net.ServerSocket(0).use { silent ->
      val held = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
      val acceptor =
          Thread.ofVirtual().start { runCatching { while (true) held += silent.accept() } }
      store.add(
          RemoteServer("hanging", "localhost", silent.localPort, testUser, key.file.toString())
      )

      connections.connectInBackground("hanging")
      var waited = 0
      while (
          connections.state("hanging").status != ConnectionState.Status.EXCHANGING_KEYS &&
              waited < 100
      ) {
        Thread.sleep(50)
        waited++
      }
      assertEquals(ConnectionState.Status.EXCHANGING_KEYS, connections.state("hanging").status)

      val started = System.nanoTime()
      connections.disconnect("hanging")
      val seconds = (System.nanoTime() - started) / 1e9

      assertEquals(ConnectionState.Status.DISCONNECTED, connections.state("hanging").status)
      assertTrue(seconds < 5, "Took $seconds s")
      // Not tried again
      Thread.sleep(500)
      assertEquals(1, held.size)
      store.delete("hanging")
      acceptor.interrupt()
      held.forEach { it.close() }
    }
  }

  @Test
  fun `connects again after the connection was lost`() {
    assertEquals(0, exec("b", "true").exitStatus)
    b.dropConnections()
    var waited = 0
    while (connections.state("b").status == ConnectionState.Status.CONNECTED && waited < 100) {
      Thread.sleep(100)
      waited++
    }
    assertEquals(ConnectionState.Status.LOST, connections.state("b").status)
    assertTrue(connections.state("b").error!!.startsWith("The connection was lost"))

    assertEquals(0, exec("b", "true").exitStatus)
    assertEquals(ConnectionState.Status.CONNECTED, connections.state("b").status)
  }

  @Test
  fun `refuses a server whose host key changed`() {
    store.add(RemoteServer("moved", b.host, b.port, testUser, key.file.toString()))
    val aKey = run {
      exec("a", "true")
      store.server("a")!!.hostKey!!
    }
    // B, though Saphire kept A's key for it
    dataSource.connection.use {
      it.prepareStatement("UPDATE servers SET host_key = ? WHERE name = 'moved'").apply {
        setString(1, aKey)
        executeUpdate()
      }
    }

    val failure = assertFailsWith<RemoteException> { exec("moved", "true") }
    assertContains(failure.message!!, "host key")
    assertEquals(ConnectionState.Status.HOST_KEY_CHANGED, connections.state("moved").status)
    assertEquals(failure.message, connections.state("moved").error)

    store.forgetHostKey("moved")
    assertEquals(0, exec("moved", "true").exitStatus)
    store.delete("moved")
  }

  @Test
  fun `syncs a repository into the source's namespace, leaving the target's own work`() {
    a.run("mkdir -p ~/work/repos && git init -q -b main ~/work/repos/app")
    commit(a, "app", "main", "one")
    commit(a, "app", "feat/x", "two")
    a.run("cd ~/work/repos/app && git tag v1 main && git tag -a -m v2 v2 feat/x")

    val first = sync("app")
    assertEquals(
        setOf("refs/remotes/a/main", "refs/remotes/a/feat/x", "refs/tags/v1", "refs/tags/v2"),
        first.updated.toSet(),
    )
    assertTrue(first.packBytes > 0)
    val onA = refs(a, "app")
    val onB = refs(b, "app")
    assertEquals(onA["refs/heads/main"], onB["refs/remotes/a/main"])
    assertEquals(onA["refs/heads/feat/x"], onB["refs/remotes/a/feat/x"])
    assertEquals(onA["refs/tags/v2"], onB["refs/tags/v2"])
    b.run(
        "cd ~/work/repos/app && git fsck --strict --no-dangling && git switch -q --detach a/feat/x"
    )
    assertEquals("two\n", b.run("cat ~/work/repos/app/two"))

    // B's own work, and a tag of its own, stay as they are
    commit(b, "app", "mine", "three")
    b.run("cd ~/work/repos/app && git tag -f v1 mine")
    val mine = refs(b, "app")["refs/heads/mine"]

    assertEquals(emptyList(), sync("app").updated)

    commit(a, "app", "main", "four")
    a.run("cd ~/work/repos/app && git branch -q -D feat/x && git tag -f v1 main")
    val second = sync("app")
    assertEquals(listOf("refs/remotes/a/main"), second.updated)
    assertEquals(listOf("refs/remotes/a/feat/x"), second.deleted)
    assertEquals(listOf("refs/tags/v1"), second.keptTags)

    val after = refs(b, "app")
    assertEquals(refs(a, "app")["refs/heads/main"], after["refs/remotes/a/main"])
    assertEquals(mine, after["refs/heads/mine"])
    assertEquals(mine, after["refs/tags/v1"])
    assertTrue("refs/remotes/a/feat/x" !in after)
    b.run("cd ~/work/repos/app && git fsck --strict --no-dangling && git status --short")

    // And back, into A's namespace for B
    val back = sync("app", from = "b", to = "a")
    assertContains(back.updated, "refs/remotes/b/mine")
    assertEquals(mine, refs(a, "app")["refs/remotes/b/mine"])
  }

  @Test
  fun `syncs an empty repository, and says plainly when the source has none`() {
    a.run("mkdir -p ~/work/repos && git init -q ~/work/repos/empty")
    assertEquals(emptyList(), sync("empty").updated)
    b.run("git -C ~/work/repos/empty rev-parse --git-dir")

    val failure = assertFailsWith<RemoteException> { sync("missing") }
    assertEquals(
        "`a` has no repository `missing`: there's nothing at `~/work/repos/missing` there. " +
            "Clone it there first, or sync it from a server that has it",
        failure.message,
    )
    // Nothing was made on the target
    assertEquals("gone\n", b.run("test -e ~/work/repos/missing || echo gone"))

    a.run("mkdir -p ~/work/repos/plain")
    val notGit = assertFailsWith<RemoteException> { sync("plain") }
    assertEquals("`~/work/repos/plain` on `a` is there, but isn't a Git repository", notGit.message)
  }

  @Test
  fun `signs in with the ssh-agent`() {
    val agent = runCatching { ProcessBuilder("ssh-agent", "-V").start() }.getOrNull()
    assumeTrue(agent != null, "No ssh-agent here")
    agent!!.waitFor()

    val socket = Files.createTempDirectory("saphire-agent").resolve("agent.sock")
    val process = ProcessBuilder("ssh-agent", "-D", "-a", socket.toString()).start()
    try {
      repeat(50) { if (!Files.exists(socket)) Thread.sleep(100) }
      val add =
          ProcessBuilder("ssh-add", key.file.toString())
              .apply { environment()["SSH_AUTH_SOCK"] = socket.toString() }
              .redirectErrorStream(true)
              .start()
      assertTrue(add.waitFor(10, TimeUnit.SECONDS) && add.exitValue() == 0)

      val agentStore =
          ServerStore(
              Database.connect(Files.createTempDirectory("saphire-test").resolve("saphire.db"))
                  .also { Database.migrate(it) }
          )
      agentStore.add(RemoteServer("a", a.host, a.port, testUser))
      Connections(agentStore, SshSettings(agentSocket = { socket.toString() })).use {
        val steps = java.util.concurrent.CopyOnWriteArrayList<ConnectionState>()
        it.onChange { name -> steps += it.state(name) }
        assertEquals(
            "$testUser\n",
            it.exec("a", "whoami", timeout, Cancellation()).output,
        )
        // Waiting for the agent's signature, between signing in and being signed in
        assertEquals(
            listOf("SIGNING_IN", "AWAITING_SIGNATURE", "SIGNING_IN", "CONNECTED"),
            steps.map { step -> step.status.name }.dropWhile { name -> name != "SIGNING_IN" },
        )
      }
    } finally {
      process.destroy()
    }
  }

  @Test
  fun `gives the agent the servers as tools`() {
    val tools = Tools(RemoteTools(store, connections, syncs))
    val call = { name: String, arguments: String ->
      tools.call(ToolCall("call", ToolCallFunction(name, arguments)))
    }

    val conversation = UUID.randomUUID()
    val definitions = tools.definitions(conversation)
    val names = definitions.map { it.function.name }
    assertContains(names, "exec")
    assertContains(names, "git_sync")
    assertContains(
        definitions.first { it.function.name == "exec" }.function.description,
        "~/work/sessions/$conversation/",
    )

    assertEquals(
        "Exit status 0. It wrote:\n$testUser\n",
        call("exec", """{"server":"a","command":"whoami"}"""),
    )
    assertContains(call("exec", """{"server":"c","command":"true"}"""), "There's no server `c`")
    assertContains(
        call("git_sync", """{"from":"a","to":"b","repo":"../etc"}"""),
        "`repo` is a directory name",
    )

    a.run("mkdir -p ~/work/repos && git init -q -b main ~/work/repos/tool")
    commit(a, "tool", "main", "one")
    assertContains(
        call("git_sync", """{"from":"a","to":"b","repo":"tool"}"""),
        "Updated: refs/remotes/a/main",
    )
    assertEquals(
        "`b` was up to date with `a`.",
        call("git_sync", """{"from":"a","to":"b","repo":"tool"}"""),
    )
    // Kept, as the sync leaves no mark of its time on `b`
    assertEquals(listOf("a"), syncs.syncsTo("b")["tool"]?.map { it.source })
    assertNull(syncs.syncsTo("a")["tool"])
  }

  @Test
  fun `lists the repositories on a server it's connected to, and on no other`() {
    b.run(
        "mkdir -p ~/work/repos/not-a-repo && cd ~/work/repos && git init -q -b main listed && " +
            "git init -q --bare -b main listed-bare.git"
    )
    commit(b, "listed", "main", "one")
    commit(b, "listed", "feature", "two")
    b.run("git -C ~/work/repos/listed fetch -q . main:refs/heads/fetched")

    connections.disconnect("b")
    assertNull(connections.listRepos("b"))
    assertEquals(ConnectionState.Status.DISCONNECTED, connections.state("b").status)

    exec("b", "true")
    val listing = assertNotNull(connections.listRepos("b"))
    assertContains(listing.otherDirectories, "not-a-repo")

    val listed = listing.repos.single { it.name == "listed" }
    assertEquals("feature", listed.branch)
    assertEquals(b.run("git -C ~/work/repos/listed rev-parse --short HEAD").trim(), listed.commit)
    assertEquals(3, listed.branches)
    assertEquals(false, listed.bare)
    assertTrue(listed.sizeBytes > 0)
    val now = System.currentTimeMillis()
    assertTrue(assertNotNull(listed.fetchedAt) in now - 60_000..now + 60_000)
    assertTrue(assertNotNull(listed.committedAt) in now - 60_000..now + 60_000)

    val bare = listing.repos.single { it.name == "listed-bare.git" }
    assertEquals(Repo("listed-bare.git", true, "main", null, null, 0, 0, null), bare)
  }

  @Test
  fun `removes a conversation's working trees, keeping its branches`() {
    val conversation = UUID.randomUUID()
    val other = UUID.randomUUID()
    a.run("mkdir -p ~/work/repos && git init -q -b main ~/work/repos/trees")
    commit(a, "trees", "main", "one")
    for (id in listOf(conversation, other)) {
      a.run("git -C ~/work/repos/trees worktree add -q --detach ~/work/sessions/$id/trees main")
    }
    a.run("git -C ~/work/sessions/$conversation/trees switch -q -c mine")

    // Only a server Saphire is connected to is cleaned up
    exec("a", "true")
    Workspaces(store, connections).remove("a", conversation)

    assertEquals("gone\n", a.run("test -e ~/work/sessions/$conversation || echo gone"))
    assertEquals(
        listOf("/home/$testUser/work/repos/trees", "/home/$testUser/work/sessions/$other/trees"),
        a.run("git -C ~/work/repos/trees worktree list --porcelain | grep ^worktree")
            .lines()
            .filter { it.isNotBlank() }
            .map { it.removePrefix("worktree ") },
    )
    // Free to check out again, as its worktree is gone
    a.run("git -C ~/work/sessions/$other/trees switch -q mine")
  }

  @Test
  fun `gives up soon on a server that never answers, after trying again`() {
    java.net.ServerSocket(0).use { silent ->
      val held = mutableListOf<java.net.Socket>()
      val acceptor =
          Thread.ofVirtual().start { runCatching { while (true) held += silent.accept() } }
      store.add(
          RemoteServer("silent", "localhost", silent.localPort, testUser, key.file.toString())
      )
      val quick =
          Connections(
              store,
              SshSettings(agentSocket = { null }, connectTimeout = Duration.ofSeconds(1)),
          )

      val started = System.nanoTime()
      val failure =
          assertFailsWith<RemoteException> { quick.exec("silent", "true", timeout, Cancellation()) }
      val seconds = (System.nanoTime() - started) / 1e9

      assertContains(failure.message!!, "didn't exchange keys")
      assertEquals(3, held.size)
      assertTrue(seconds < 10, "Took $seconds s")
      quick.close()
      store.delete("silent")
      acceptor.interrupt()
      held.forEach { it.close() }
    }
  }

  @Test
  fun `says why a key file won't do`() {
    val publicKey = Files.createTempFile("saphire-key", ".pub")
    Files.writeString(publicKey, key.publicKey + "\n")
    store.add(RemoteServer("pub", a.host, a.port, testUser, publicKey.toString()))

    val failure = assertFailsWith<RemoteException> { exec("pub", "true") }
    assertContains(failure.message!!, "There's no private key")
    assertEquals(ConnectionState.Status.FAILED, connections.state("pub").status)
    store.delete("pub")
  }

  @Test
  fun `signs in with a key file ssh-keygen wrote`() {
    val keygen = runCatching { ProcessBuilder("ssh-keygen", "--help").start() }.getOrNull()
    assumeTrue(keygen != null, "No ssh-keygen here")
    val directory = Files.createTempDirectory("saphire-keygen")
    val file = directory.resolve("id_ed25519")
    val made =
        ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", file.toString()).start()
    assertTrue(made.waitFor(10, TimeUnit.SECONDS) && made.exitValue() == 0)
    val publicKey = Files.readString(directory.resolve("id_ed25519.pub")).trim()
    a.run("echo '$publicKey' >> ~/.ssh/authorized_keys")
    store.add(RemoteServer("keygen", a.host, a.port, testUser, file.toString()))

    assertEquals("$testUser\n", exec("keygen", "whoami").output)
    store.delete("keygen")
  }
}
