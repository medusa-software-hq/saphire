plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.ksp)
  alias(libs.plugins.micronaut.library)

  application
}

// Saphire's backend, in one process: the API's controllers, the agent that answers in the
// background, and the SQLite database they share
dependencies {
  implementation("io.micronaut:micronaut-http-server-netty")
  implementation("io.micronaut.kotlin:micronaut-kotlin-runtime")
  implementation("io.micronaut.serde:micronaut-serde-jackson")
  // The servers' changes, pushed to the page as server-sent events
  implementation("io.projectreactor:reactor-core")
  implementation("com.zaxxer:HikariCP")
  implementation("org.flywaydb:flyway-core")
  implementation(libs.sqlite.jdbc)
  // SSH to the remote servers, in this process; Ed25519 keys need EdDSA
  implementation(libs.sshd.core)
  // Reading and writing the servers' files, over the same sessions
  implementation(libs.sshd.sftp)
  runtimeOnly(libs.eddsa)
  runtimeOnly("ch.qos.logback:logback-classic")

  testImplementation("io.micronaut:micronaut-http-client")
  testImplementation(libs.kotlin.test)
  // Remote servers in containers: OpenSSH and Git
  testImplementation(libs.testcontainers)
}

micronaut {
  runtime("netty")
  testRuntime("junit5")
  processing {
    incremental(true)
    annotations("software.medusa.saphire.*")
  }
}

application {
  mainClass = "software.medusa.saphire.backend.MainKt"
  applicationDefaultJvmArgs =
      listOf(
          // SQLite's driver loads its native library
          "--enable-native-access=ALL-UNNAMED",
          // Saphire holds open SSH sessions: no other process may load an agent into it
          "-XX:+DisableAttachMechanism",
      )
}

// Interactive, with the model's key from the developer's environment
tasks.named<JavaExec>("run") { standardInput = System.`in` }

tasks.withType<Test>().configureEach { jvmArgs("--enable-native-access=ALL-UNNAMED") }
