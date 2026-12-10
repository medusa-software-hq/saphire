package software.medusa.saphire.backend.remote

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile

/** The user Saphire signs in as on the test servers. */
const val testUser = "dev"

private const val sshPort = 22

private const val keyType = "ssh-ed25519"

private const val keySize = 256

/** A key pair, and its private key in a file, as OpenSSH writes it. */
class TestKey {
  val keyPair: KeyPair = KeyUtils.generateKeyPair(keyType, keySize)

  val publicKey: String = PublicKeyEntry.toString(keyPair.public)

  val file: Path =
      Files.createTempFile(
              "saphire-key",
              "",
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
          )
          .also { path ->
            Files.newOutputStream(path).use {
              OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(keyPair, "test", null, it)
            }
          }
}

/** The image of a test server: OpenSSH's server and Git, on Ubuntu. */
private val image =
    ImageFromDockerfile("saphire-test-server", false)
        .withFileFromString(
            "Dockerfile",
            """
            FROM ubuntu:24.04
            RUN apt-get update \
              && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
                openssh-server git procps \
              && rm -rf /var/lib/apt/lists/* \
              && mkdir -p /run/sshd \
              && useradd -m -s /bin/sh -p '*' $testUser \
              && mkdir -m 700 /home/$testUser/.ssh \
              && chown $testUser /home/$testUser/.ssh \
              && printf 'PasswordAuthentication no\nAllowTcpForwarding no\n' >> /etc/ssh/sshd_config
            # Host keys of its own, not the image's
            CMD rm /etc/ssh/ssh_host_* && ssh-keygen -A \
              && echo "${'$'}AUTHORIZED_KEY" > /home/$testUser/.ssh/authorized_keys \
              && chown $testUser /home/$testUser/.ssh/authorized_keys \
              && exec /usr/sbin/sshd -D -e
            """
                .trimIndent(),
        )

/** A remote server in a container, which lets in [key]. */
class TestServer(key: TestKey) : AutoCloseable {
  private val container =
      GenericContainer(image)
          .withEnv("AUTHORIZED_KEY", key.publicKey)
          .withExposedPorts(sshPort)
          .waitingFor(Wait.forLogMessage(".*Server listening.*", 1))
          .apply {
            start()
            execInContainer(
                "su",
                testUser,
                "-c",
                "git config --global user.name Dev && git config --global user.email dev@example.com",
            )
          }

  val host: String = container.host

  val port: Int = container.getMappedPort(sshPort)

  /** Runs [command] as the user, failing unless it ends well; gives its output. */
  fun run(command: String): String {
    val result = container.execInContainer("su", testUser, "-c", command)
    check(result.exitCode == 0) { "`$command` failed: ${result.stderr}" }
    return result.stdout
  }

  /** Runs [command] as root, failing unless it ends well; gives its output. */
  fun runAsRoot(command: String): String {
    val result = container.execInContainer("sh", "-c", command)
    check(result.exitCode == 0) { "`$command` failed: ${result.stderr}" }
    return result.stdout
  }

  /** Stops its SSH server's connections, as a network that failed would. */
  fun dropConnections() {
    container.execInContainer("sh", "-c", "pkill -f 'sshd-session|sshd: $testUser' || true")
  }

  override fun close() = container.stop()
}
