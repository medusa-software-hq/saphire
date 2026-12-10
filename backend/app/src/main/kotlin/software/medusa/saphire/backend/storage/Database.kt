package software.medusa.saphire.backend.storage

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Files
import java.nio.file.Path
import javax.sql.DataSource
import org.flywaydb.core.Flyway

/**
 * How each connection is set up: cascading deletes, a journal that lets reads go on while one
 * connection writes, writers that wait for each other rather than fail, and transactions that take
 * the write lock as they begin, so two of them can't both read a conversation as idle and then fail
 * to write.
 */
private const val connectionSettings =
    "foreign_keys=true&journal_mode=WAL&busy_timeout=10000&transaction_mode=IMMEDIATE"

private const val maxConnections = 4

/** The SQLite database the conversations are kept in, a file on this machine. */
data object Database {
  /** A pool of connections to the database in the file at [path], made if it isn't there. */
  fun connect(path: Path): HikariDataSource {
    path.toAbsolutePath().parent?.let { Files.createDirectories(it) }

    return HikariDataSource(
        HikariConfig().apply {
          jdbcUrl = "jdbc:sqlite:${path.toAbsolutePath()}?$connectionSettings"
          maximumPoolSize = maxConnections
          poolName = "database"
        }
    )
  }

  /** Brings the schema up to date, as Saphire starts. */
  fun migrate(dataSource: DataSource) {
    Flyway.configure().dataSource(dataSource).load().migrate()
  }
}
