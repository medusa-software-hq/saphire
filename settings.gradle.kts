plugins {
  // Allow automatic download of JDKs
  id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "saphire"

include(
    // The whole backend, in one process: the API, the agent that answers, and the SQLite database
    // they share
    ":backend:app",
)
