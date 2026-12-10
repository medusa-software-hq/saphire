package software.medusa.saphire.backend.remote

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import software.medusa.saphire.backend.agent.Cancellation

/** What a path names on a server. */
enum class FileKind {
  FILE,
  DIRECTORY,
  LINK,
  OTHER,
}

/** An entry of a directory: a file, a directory, a link or another kind of thing in it. */
data class DirectoryEntry(val name: String, val kind: FileKind, val size: Long)

/** What a path is, as [RemoteFiles.target] tells it. */
data class FileInfo(val kind: FileKind, val size: Long)

/** A run of a text file's lines, as [RemoteFiles.readLines] gives them. */
data class Lines(
    /** The line numbered [first] and those after it, without their line endings. */
    val lines: List<String>,
    /** From 1. */
    val first: Long,
    /** How many lines the file has, if they were all read; none if more follow [lines]. */
    val total: Long?,
)

/** The file's bytes aren't UTF-8 text, so they can't be shown or changed as text. */
class NotTextException(path: String, why: String) : RemoteException("`$path` $why")

/**
 * A server's files, over the SFTP subsystem of Saphire's SSH session to it: a channel of the same
 * session, so it signs in to nothing again. Paths are absolute, or relative to the user's home
 * directory, where SFTP starts; `~` and `~/…` name the home directory too, as SFTP itself doesn't.
 * Each failure is a [RemoteException] that names the server and the path.
 */
class RemoteFiles internal constructor(private val server: String, private val sftp: SftpClient) {
  /** What [path] is, following links; none if there's nothing, or a link to nothing. */
  fun target(path: String): FileInfo? =
      try {
        val attributes = sftp.stat(resolve(path))
        FileInfo(kindOf(attributes), attributes.size)
      } catch (exception: SftpException) {
        if (isMissing(exception)) null else throw failure(path, exception)
      }

  /** The entries of directory [path], by name, leaving out `.` and `..`. */
  fun list(path: String): List<DirectoryEntry> =
      at(path) {
        sftp
            .readDir(resolve(path))
            .filter { it.filename != "." && it.filename != ".." }
            .map { DirectoryEntry(it.filename, kindOf(it.attributes), it.attributes.size) }
            .sortedBy { it.name }
      }

  /**
   * Up to [limit] lines of text file [path] from line [first] on, and fewer if the next would make
   * them longer than [maxChars] in all; it's read only as far as that. Fails with a
   * [NotTextException] if what's read of it isn't UTF-8 text.
   */
  fun readLines(path: String, first: Long, limit: Long, maxChars: Int): Lines =
      at(path) {
        sftp.read(resolve(path)).use { stream ->
          val reader = BufferedReader(InputStreamReader(stream, strictUtf8()))
          val lines = mutableListOf<String>()
          var chars = 0
          var number = 0L
          try {
            var line = reader.readLine()
            val full = { lines.size >= limit || lines.isNotEmpty() && chars >= maxChars }
            while (line != null && !full()) {
              if ('\u0000' in line) throw NotTextException(path, "holds binary data, not text")
              number++
              if (number >= first) {
                lines += line
                chars += line.length
              }
              line = reader.readLine()
            }
            Lines(lines, first, if (line == null) number else null)
          } catch (_: CharacterCodingException) {
            throw NotTextException(path, "isn't UTF-8 text")
          }
        }
      }

  /**
   * File [path]'s text, if it's no longer than [maxBytes]; fails with a [NotTextException] if it
   * isn't UTF-8 text.
   */
  fun readText(path: String, maxBytes: Long): String {
    val size = target(path)?.size ?: throw missing(path)
    if (size > maxBytes) {
      throw RemoteException(
          "`$path` on `$server` is $size bytes, more than the $maxBytes this takes: use exec"
      )
    }
    val bytes = at(path) { sftp.read(resolve(path)).use { it.readAllBytes() } }
    return decode(path, bytes)
  }

  /**
   * Writes [text] to file [path], as UTF-8: makes it, and the directories it's in, if they're
   * missing, or replaces what it held, keeping its permissions.
   */
  fun writeText(path: String, text: String) {
    makeParentsOf(path)
    at(path) { sftp.write(resolve(path)).use { it.write(text.toByteArray(Charsets.UTF_8)) } }
  }

  private fun makeParentsOf(path: String) {
    val parent = resolve(path).substringBeforeLast('/', "")
    if (parent.isEmpty() || parent == "." || target(parent) != null) return
    makeParentsOf(parent)
    at(parent) { sftp.mkdir(parent) }
  }

  private fun <T> at(path: String, block: () -> T): T =
      try {
        block()
      } catch (exception: SftpException) {
        throw failure(path, exception)
      }

  private fun missing(path: String) = RemoteException("There's nothing at `$path` on `$server`")

  private fun failure(path: String, exception: SftpException): RemoteException =
      when (exception.status) {
        SftpConstants.SSH_FX_NO_SUCH_FILE,
        SftpConstants.SSH_FX_NO_SUCH_PATH -> missing(path)
        SftpConstants.SSH_FX_PERMISSION_DENIED ->
            RemoteException("`$server` denied access to `$path`", exception)
        SftpConstants.SSH_FX_NOT_A_DIRECTORY ->
            RemoteException("Something on the way to `$path` on `$server` isn't a directory")
        SftpConstants.SSH_FX_FILE_IS_A_DIRECTORY ->
            RemoteException("`$path` on `$server` is a directory")
        SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM,
        SftpConstants.SSH_FX_QUOTA_EXCEEDED -> RemoteException("`$server` is out of room")
        else ->
            RemoteException(
                "`$server` failed on `$path`: ${exception.message ?: "status ${exception.status}"}",
                exception,
            )
      }

  companion object {
    private fun isMissing(exception: SftpException) =
        exception.status == SftpConstants.SSH_FX_NO_SUCH_FILE ||
            exception.status == SftpConstants.SSH_FX_NO_SUCH_PATH

    private fun kindOf(attributes: SftpClient.Attributes) =
        when {
          attributes.isSymbolicLink -> FileKind.LINK
          attributes.isDirectory -> FileKind.DIRECTORY
          attributes.isRegularFile -> FileKind.FILE
          else -> FileKind.OTHER
        }

    /** [path] as SFTP takes it: relative to the home directory, unless it's absolute. */
    internal fun resolve(path: String): String =
        when {
          path == "~" -> "."
          path.startsWith("~/") -> path.removePrefix("~/").ifEmpty { "." }
          else -> path
        }

    private fun strictUtf8() =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

    /** [bytes] as UTF-8 text; fails with a [NotTextException] if they aren't. */
    private fun decode(path: String, bytes: ByteArray): String {
      if (bytes.contains(0)) throw NotTextException(path, "holds binary data, not text")
      return try {
        strictUtf8().decode(ByteBuffer.wrap(bytes)).toString()
      } catch (_: CharacterCodingException) {
        throw NotTextException(path, "isn't UTF-8 text")
      }
    }
  }
}

/**
 * Works on the files of server [name] with [work], over SFTP, connecting to it if Saphire isn't.
 * Stops as soon as [cancellation] is cancelled. A server whose SSH daemon offers no SFTP, as one
 * missing its `sftp-server` program, fails with a [RemoteException] that says so.
 */
fun <T> Connections.files(name: String, cancellation: Cancellation, work: (RemoteFiles) -> T): T {
  val session = session(name)
  val sftp =
      try {
        SftpClientFactory.instance().createSftpClient(session)
      } catch (exception: IOException) {
        if (!session.isOpen) throw RemoteException("The connection to `$name` was lost", exception)
        throw RemoteException(
            "`$name` offers no SFTP, so its files can't be read or written this way: its SSH " +
                "server may lack an `sftp-server` program. Use exec instead.",
            exception,
        )
      }
  return cancellation.closingOnCancel(sftp) { work(RemoteFiles(name, it)) }
}
