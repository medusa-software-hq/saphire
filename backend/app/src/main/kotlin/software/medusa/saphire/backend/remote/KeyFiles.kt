package software.medusa.saphire.backend.remote

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyPair
import org.apache.sshd.common.util.io.resource.PathResource
import org.apache.sshd.common.util.security.SecurityUtils

/** Why [exception] happened, in the words of its first cause, which MINA wraps in its own. */
internal fun reasonOf(exception: Throwable): String {
  val root = generateSequence(exception) { it.cause }.last()
  return root.message ?: root.javaClass.simpleName
}

/** The key pairs in the private key file [file], or why there are none Saphire can use. */
internal fun keysIn(file: String): List<KeyPair> {
  val path = Path.of(file.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home")))
  if (!Files.isReadable(path)) throw RemoteException("Can't read the key file `$file`")
  val keys =
      try {
        Files.newInputStream(path).use {
          SecurityUtils.loadKeyPairIdentities(null, PathResource(path), it, null)
        }
      } catch (exception: GeneralSecurityException) {
        throw RemoteException("Can't read the key file `$file`: ${reasonOf(exception)}", exception)
      } catch (exception: IOException) {
        throw RemoteException(
            "Can't read the key file `$file`: ${reasonOf(exception)}. If it has a passphrase, " +
                "add it to the ssh-agent and leave the key file empty",
            exception,
        )
      }
  if (keys == null || !keys.iterator().hasNext()) {
    throw RemoteException(
        "There's no private key in `$file`: name the private key file, like `~/.ssh/id_ed25519`, " +
            "not its `.pub`"
    )
  }
  return keys.toList()
}
