package software.medusa.saphire.backend.agent

import java.util.UUID
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.remote.DirectoryEntry
import software.medusa.saphire.backend.remote.FileKind
import software.medusa.saphire.backend.remote.Lines
import software.medusa.saphire.backend.remote.RemoteException
import software.medusa.saphire.backend.remote.files
import software.medusa.saphire.backend.remote.sessionDirectory

private const val defaultLines = 2000L

/** At most this much of a file is shown at once, however many lines are asked for. */
private const val maxShownKb = 100

private const val maxShownChars = maxShownKb * 1000

/** A longer line is cut, so one line of minified code doesn't take it all. */
private const val maxLineChars = 2000

private const val maxEntries = 1000

/** `edit` reads the whole file, and writes it back: it's for text files of up to this size. */
private const val maxEditBytes = 8L * 1024 * 1024

/**
 * The agent's tools for the files on the remote servers: reading a file or a directory, writing a
 * file, and changing a piece of one. They work over SFTP, in the server's SSH session, so they run
 * no shell, and their failures say what failed.
 */
class FileTools(private val servers: ServerChoice, private val connections: Connections) {
  /** The tools, as the model is told of them in conversation [conversationId]. */
  fun definitions(conversationId: UUID): List<ToolDefinition> {
    val session = sessionDirectory(conversationId)
    val where =
        "A path is absolute, or relative to the user's home directory; `~/` works too. Work in " +
            "this conversation's worktrees, in `$session/`, unless the user says otherwise."
    val server = "server" to servers.property("The server the file is on")
    val path = "path" to stringProperty("The file's path")
    return listOf(
        ToolDefinition(
            ToolFunction(
                "read",
                "Reads a text file on a remote server, giving its lines numbered from 1, as " +
                    "`cat -n` does: $defaultLines at most by default, and about " +
                    "$maxShownKb KB at most at once. For a longer file, read on " +
                    "with `offset`, or read just the part you need. Reading a directory lists " +
                    "it, a `/` after each directory's name. $where",
                objectOf(
                    server,
                    "path" to stringProperty("The file's or directory's path"),
                    "offset" to integerProperty("The line to start at; 1 by default"),
                    "limit" to integerProperty("How many lines to read; $defaultLines by default"),
                    required = listOf("server", "path"),
                ),
            )
        ),
        ToolDefinition(
            ToolFunction(
                "write",
                "Writes a text file on a remote server, as UTF-8: makes it, and the directories " +
                    "it's in, if they're missing, or replaces all it held, keeping its " +
                    "permissions. To change part of a file, use `edit`. $where",
                objectOf(
                    server,
                    path,
                    "content" to stringProperty("All the file's new text"),
                    required = listOf("server", "path", "content"),
                ),
            )
        ),
        ToolDefinition(
            ToolFunction(
                "edit",
                "Changes a text file on a remote server by replacing a piece of its text with " +
                    "another, exactly as given, line endings and indentation included; not the " +
                    "line numbers `read` adds. The piece must be in the file once, unless " +
                    "`replace_all` is set: give enough of the text around it to tell it apart. " +
                    where,
                objectOf(
                    server,
                    path,
                    "old_text" to stringProperty("The text to replace"),
                    "new_text" to stringProperty("The text to put in its place"),
                    "replace_all" to
                        booleanProperty("Whether to replace it everywhere it is; false by default"),
                    required = listOf("server", "path", "old_text", "new_text"),
                ),
            )
        ),
    )
  }

  /** Runs [name] if it's one of these tools; none if it isn't. */
  fun call(name: String, arguments: Arguments, cancellation: Cancellation): String? =
      try {
        when (name) {
          "read" -> read(arguments, cancellation)
          "write" -> write(arguments, cancellation)
          "edit" -> edit(arguments, cancellation)
          else -> null
        }
      } catch (exception: RemoteException) {
        throw ToolException(exception.message ?: "The server failed", exception)
      }

  private fun pathIn(arguments: Arguments): String {
    val path = arguments.string("path")
    if (path.isBlank()) throw ToolException("`path` is empty")
    return path
  }

  private fun read(arguments: Arguments, cancellation: Cancellation): String {
    val server = servers.of(arguments)
    val path = pathIn(arguments)
    val offset = arguments.long("offset") ?: 1
    if (offset < 1) throw ToolException("`offset` is a line number, from 1")
    val limit = arguments.long("limit") ?: defaultLines
    if (limit < 1) throw ToolException("`limit` must be 1 or more")

    return connections.files(server, cancellation) { files ->
      val target =
          files.target(path) ?: throw ToolException("There's nothing at `$path` on `$server`")
      when (target.kind) {
        FileKind.DIRECTORY -> listing(files.list(path), path, server)
        FileKind.FILE ->
            numbered(
                files.readLines(path, offset, limit, maxShownChars),
                path,
                server,
                target.size,
            )
        else -> throw ToolException("`$path` on `$server` is neither a file nor a directory")
      }
    }
  }

  private fun listing(entries: List<DirectoryEntry>, path: String, server: String): String {
    if (entries.isEmpty()) return "`$path` on `$server` is an empty directory."
    return buildString {
      append("`$path` on `$server` is a directory of ${count(entries.size, "entry", "entries")}:")
      for (entry in entries.take(maxEntries)) {
        append('\n').append(entry.name)
        when (entry.kind) {
          FileKind.DIRECTORY -> append('/')
          FileKind.LINK -> append(" (a link)")
          FileKind.OTHER -> append(" (neither a file nor a directory)")
          FileKind.FILE -> append(" (${count(entry.size, "byte", "bytes")})")
        }
      }
      if (entries.size > maxEntries) append("\n… and ${entries.size - maxEntries} more")
    }
  }

  /** The [read] lines of file [path], of [size] bytes, numbered. */
  private fun numbered(read: Lines, path: String, server: String, size: Long): String {
    val total = read.total
    val last = read.first + read.lines.size - 1
    val header =
        when {
          total == 0L -> return "`$path` on `$server` is empty."
          read.lines.isEmpty() ->
              throw ToolException(
                  "`$path` on `$server` has only ${count(total!!, "line", "lines")}"
              )
          total == null ->
              "`$path` on `$server`, lines ${read.first} to $last; more follow, of " +
                  "${count(size, "byte", "bytes")} in all: read on from `offset` ${last + 1}."
          read.first == 1L -> "`$path` on `$server`, all ${count(total, "line", "lines")}:"
          else -> "`$path` on `$server`, lines ${read.first} to $last, its last:"
        }
    return buildString {
      append(header).append('\n')
      read.lines.forEachIndexed { index, line ->
        append(String.format("%6d\t", read.first + index)).append(cut(line)).append('\n')
      }
    }
  }

  private fun cut(line: String): String =
      if (line.length <= maxLineChars) line
      else line.take(maxLineChars) + " [… ${line.length - maxLineChars} more characters]"

  private fun write(arguments: Arguments, cancellation: Cancellation): String {
    val server = servers.of(arguments)
    val path = pathIn(arguments)
    val content = arguments.string("content")
    val bytes = content.toByteArray(Charsets.UTF_8).size

    return connections.files(server, cancellation) { files ->
      val before = files.target(path)
      if (before != null && before.kind != FileKind.FILE) {
        throw ToolException("`$path` on `$server` isn't a file")
      }
      files.writeText(path, content)
      val what = count(bytes.toLong(), "byte", "bytes")
      if (before == null) "Wrote `$path` on `$server`, a new file of $what."
      else
          "Wrote `$path` on `$server`: $what, where it held ${count(before.size, "byte", "bytes")}."
    }
  }

  private fun edit(arguments: Arguments, cancellation: Cancellation): String {
    val server = servers.of(arguments)
    val path = pathIn(arguments)
    val old = arguments.string("old_text")
    val new = arguments.string("new_text")
    val all = arguments.boolean("replace_all") ?: false
    if (old.isEmpty()) throw ToolException("`old_text` is empty")
    if (old == new) throw ToolException("`old_text` and `new_text` are the same")

    return connections.files(server, cancellation) { files ->
      val target =
          files.target(path) ?: throw ToolException("There's nothing at `$path` on `$server`")
      if (target.kind != FileKind.FILE) throw ToolException("`$path` on `$server` isn't a file")
      val text = files.readText(path, maxEditBytes)
      val first = text.indexOf(old)
      if (first == -1) {
        val crlf =
            if ("\r\n" in text && "\r\n" !in old)
                " Its lines end in CR LF, which `old_text`'s " + "don't."
            else ""
        throw ToolException("`old_text` isn't in `$path` on `$server`.$crlf")
      }
      val times = occurrences(text, old)
      if (times > 1 && !all) {
        throw ToolException(
            "`old_text` is in `$path` on `$server` $times times: give more of the text around " +
                "the one to replace, or set `replace_all`"
        )
      }
      val changed =
          if (all) text.replace(old, new)
          else text.substring(0, first) + new + text.substring(first + old.length)
      files.writeText(path, changed)
      val line = text.substring(0, first).count { it == '\n' } + 1
      if (times == 1) "Replaced the text at line $line of `$path` on `$server`."
      else "Replaced the text $times times in `$path` on `$server`, first at line $line."
    }
  }
}

private fun occurrences(text: String, piece: String): Int {
  var times = 0
  var from = text.indexOf(piece)
  while (from != -1) {
    times++
    from = text.indexOf(piece, from + piece.length)
  }
  return times
}

private fun count(n: Long, one: String, many: String) = "$n ${if (n == 1L) one else many}"

private fun count(n: Int, one: String, many: String) = count(n.toLong(), one, many)
