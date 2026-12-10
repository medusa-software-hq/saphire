package software.medusa.saphire.backend

import java.nio.file.Path
import software.medusa.saphire.backend.agent.LlmSettings

/** Where the frontend's dev server forwards the API, unless `SAPHIRE_PORT` says otherwise. */
private const val defaultPort = 8080

private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

/**
 * Saphire on this machine, keeping its data in `SAPHIRE_DATA_DIR` (`~/.saphire` by default) and
 * asking the model named by `SAPHIRE_LLM_*`. It starts without a key, and says so as it answers.
 */
fun main() {
  val apiKey = env("SAPHIRE_LLM_API_KEY")
  val defaults = LlmSettings(apiKey = { apiKey })
  val llm =
      defaults.copy(
          baseUrl = env("SAPHIRE_LLM_BASE_URL") ?: defaults.baseUrl,
          model = env("SAPHIRE_LLM_MODEL") ?: defaults.model,
      )

  val dataDir =
      env("SAPHIRE_DATA_DIR")?.let { Path.of(it) }
          ?: Path.of(System.getProperty("user.home"), ".saphire")
  val port = env("SAPHIRE_PORT")?.toInt() ?: defaultPort

  val saphire = SaphireStarter.start(port, dataDir.resolve("saphire.db"), llm)
  Runtime.getRuntime().addShutdownHook(Thread(saphire::close))

  println("Saphire is listening on http://localhost:${saphire.port}, keeping its data in $dataDir")
  if (apiKey == null) println("No SAPHIRE_LLM_API_KEY is set: the agent can't answer until it is")
  Thread.currentThread().join()
}
