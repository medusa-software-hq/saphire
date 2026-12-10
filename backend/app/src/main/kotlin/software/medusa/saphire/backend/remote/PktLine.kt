package software.medusa.saphire.backend.remote

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The longest pkt-line Git allows, its four bytes of length included. */
private const val maxPktLength = 65520

private const val lengthDigits = 4

/** Reads Git's pkt-lines: each one's length, as four hex digits, then its bytes. */
class PktLineReader(private val input: InputStream) {
  /** The next line's bytes; none for a flush-pkt, `0000`. */
  fun read(): ByteArray? {
    val length = String(readExactly(lengthDigits), Charsets.US_ASCII).toIntOrNull(16)
    return when {
      length == null -> throw IOException("Git said something that isn't a pkt-line")
      length == 0 -> null
      length < lengthDigits || length > maxPktLength ->
          throw IOException("Git sent a pkt-line $length bytes long")
      else -> readExactly(length - lengthDigits)
    }
  }

  /** The next line as text, without its newline; none for a flush-pkt. */
  fun readText(): String? = read()?.let { String(it, Charsets.UTF_8).removeSuffix("\n") }

  private fun readExactly(length: Int): ByteArray {
    val bytes = input.readNBytes(length)
    if (bytes.size < length) throw EOFException("Git ended its answer early")
    return bytes
  }
}

/** Writes Git's pkt-lines. */
class PktLineWriter(private val output: OutputStream) {
  fun write(text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    output.write("%04x".format(bytes.size + lengthDigits).toByteArray(Charsets.US_ASCII))
    output.write(bytes)
  }

  fun flush() {
    output.write("0000".toByteArray(Charsets.US_ASCII))
    output.flush()
  }
}

/** What a Git server said it has, as it starts: its refs and what it can do. */
data class Advertisement(val refs: Map<String, String>, val capabilities: Set<String>) {
  val objectFormat =
      capabilities.firstOrNull { it.startsWith("object-format=") }?.substringAfter('=') ?: "sha1"

  fun can(capability: String) = capability in capabilities

  companion object {
    /** Reads it, up to its flush-pkt, from `git upload-pack` or `git receive-pack`. */
    fun read(reader: PktLineReader): Advertisement {
      val refs = linkedMapOf<String, String>()
      var capabilities = emptySet<String>()
      var first = true
      var line = reader.readText()
      while (line != null) {
        val refLine = line.substringBefore('\u0000')
        if (first) {
          capabilities =
              line.substringAfter('\u0000', "").split(' ').filter { it.isNotEmpty() }.toSet()
          first = false
        }
        val ref = refLine.substringAfter(' ')
        // An empty repository names its capabilities on a line of no ref; peeled tags aren't refs
        if (!ref.endsWith("^{}") && ref != "HEAD") refs[ref] = refLine.substringBefore(' ')
        line = reader.readText()
      }
      return Advertisement(refs, capabilities)
    }
  }
}
