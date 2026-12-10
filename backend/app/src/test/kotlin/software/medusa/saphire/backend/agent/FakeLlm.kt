package software.medusa.saphire.backend.agent

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

/** A streamed completion that says [text], the way OpenRouter sends one. */
fun textAnswer(vararg pieces: String): String = buildString {
  append(": OPENROUTER PROCESSING\n\n")
  append("""data: {"id":"x","choices":[{"index":0,"delta":{"role":"assistant","content":""}}]}""")
  append("\n\n")
  for (piece in pieces) {
    append("""data: {"id":"x","choices":[{"index":0,"delta":{"content":"$piece"}}]}""")
    append("\n\n")
  }
  append("""data: {"id":"x","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
  append("\n\ndata: [DONE]\n\n")
}

/** A streamed completion that calls a tool, its arguments split in two pieces. */
fun toolCallAnswer(id: String, name: String, arguments: String): String {
  val half = arguments.length / 2
  val escape = { text: String -> text.replace("\\", "\\\\").replace("\"", "\\\"") }
  return buildString {
    append(
        """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"$id",""" +
            """"type":"function","function":{"name":"$name","arguments":""}}]}}]}"""
    )
    append("\n\n")
    for (piece in listOf(arguments.take(half), arguments.drop(half))) {
      append(
          """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,""" +
              """"function":{"arguments":"${escape(piece)}"}}]}}]}"""
      )
      append("\n\n")
    }
    append("""data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""")
    append("\n\ndata: [DONE]\n\n")
  }
}

/** Stands in for the model's API, answering with the [answers] queued, in order. */
class FakeLlm : AutoCloseable {
  val requests = ConcurrentLinkedQueue<String>()

  val answers = ConcurrentLinkedQueue<String>()

  var status = 200

  /** Holds answers back until it's opened, to look at a job while it runs. */
  @Volatile var gate = CountDownLatch(0)

  private val server =
      HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
        executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        createContext("/v1/chat/completions") { exchange ->
          requests += exchange.requestBody.readAllBytes().decodeToString()
          gate.await()

          val body = (answers.poll() ?: textAnswer("No more answers")).toByteArray()

          exchange.responseHeaders.add("Content-Type", "text/event-stream")
          exchange.sendResponseHeaders(status, body.size.toLong())
          exchange.responseBody.use { it.write(body) }
        }
        start()
      }

  val baseUrl = "http://localhost:${server.address.port}/v1"

  fun reset() {
    requests.clear()
    answers.clear()
    status = 200
    gate = CountDownLatch(0)
  }

  override fun close() = server.stop(0)
}
