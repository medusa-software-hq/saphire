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
  implementation("com.zaxxer:HikariCP")
  implementation("org.flywaydb:flyway-core")
  implementation(libs.sqlite.jdbc)
  runtimeOnly("ch.qos.logback:logback-classic")

  testImplementation("io.micronaut:micronaut-http-client")
  testImplementation(libs.kotlin.test)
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
  // SQLite's driver loads its native library
  applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// Interactive, with the model's key from the developer's environment
tasks.named<JavaExec>("run") { standardInput = System.`in` }

tasks.withType<Test>().configureEach { jvmArgs("--enable-native-access=ALL-UNNAMED") }
