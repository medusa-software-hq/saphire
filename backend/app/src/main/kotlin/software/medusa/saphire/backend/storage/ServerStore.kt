package software.medusa.saphire.backend.storage

import io.micronaut.serde.annotation.Serdeable
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/** A remote server the agent works on, over SSH. */
@Serdeable
data class RemoteServer(
    /** What the agent and the user call it, like `work-a`. */
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    /** A private key file on this machine; none to sign in with the ssh-agent. */
    val identityFile: String? = null,
    val primary: Boolean = false,
    /** The host key, in OpenSSH's form, kept the first time Saphire connected. */
    val hostKey: String? = null,
)

/** Keeps the remote servers; at most one of them is the primary. */
class ServerStore(private val dataSource: DataSource) {
  fun servers(): List<RemoteServer> =
      dataSource.connection.use { connection ->
        connection.query("SELECT * FROM servers ORDER BY is_primary DESC, name") { serverOf(it) }
      }

  fun server(name: String): RemoteServer? =
      dataSource.connection.use { connection ->
        connection
            .query("SELECT * FROM servers WHERE name = ?", name) { serverOf(it) }
            .singleOrNull()
      }

  fun primary(): RemoteServer? = servers().firstOrNull { it.primary }

  /** Adds [server], the primary if it's the first; false if one has its name already. */
  fun add(server: RemoteServer): Boolean = dataSource.transaction { connection ->
    val exists =
        connection.query("SELECT 1 FROM servers WHERE name = ?", server.name) { true }.any()
    if (exists) return@transaction false
    val first = connection.query("SELECT count(*) FROM servers") { it.getInt(1) }.single() == 0
    if (server.primary && !first) connection.update("UPDATE servers SET is_primary = 0")
    connection.update(
        "INSERT INTO servers (name, host, port, user, identity_file, is_primary) " +
            "VALUES (?, ?, ?, ?, ?, ?)",
        server.name,
        server.host,
        server.port,
        server.user,
        server.identityFile,
        if (server.primary || first) 1 else 0,
    )
    true
  }

  /**
   * Changes where [name] is and how Saphire signs in to it; false if there's no such server. A new
   * host or port forgets the host key kept for the old one.
   */
  fun update(name: String, host: String, port: Int, user: String, identityFile: String?): Boolean =
      dataSource.connection.use { connection ->
        connection.update(
            """
            UPDATE servers SET
              host_key = CASE WHEN host = ? AND port = ? THEN host_key END,
              host = ?, port = ?, user = ?, identity_file = ?
            WHERE name = ?
            """,
            host,
            port,
            host,
            port,
            user,
            identityFile,
            name,
        ) > 0
      }

  /** Makes [name] the primary, and no other; false if there's no such server. */
  fun makePrimary(name: String): Boolean = dataSource.transaction { connection ->
    if (connection.query("SELECT 1 FROM servers WHERE name = ?", name) { true }.isEmpty()) {
      return@transaction false
    }
    connection.update("UPDATE servers SET is_primary = 0 WHERE is_primary = 1")
    connection.update("UPDATE servers SET is_primary = 1 WHERE name = ?", name)
    true
  }

  fun delete(name: String): Boolean =
      dataSource.connection.use { it.update("DELETE FROM servers WHERE name = ?", name) > 0 }

  /** Keeps [hostKey] as [name]'s, if none is kept yet; false if another one is. */
  fun trustHostKey(name: String, hostKey: String): Boolean =
      try {
        dataSource.transaction { connection ->
          val kept =
              connection
                  .query("SELECT host_key FROM servers WHERE name = ?", name) {
                    it.getString(1) ?: ""
                  }
                  .singleOrNull() ?: return@transaction false
          when (kept) {
            "" -> {
              connection.update("UPDATE servers SET host_key = ? WHERE name = ?", hostKey, name)
              true
            }
            else -> kept == hostKey
          }
        }
      } catch (_: SQLException) {
        false
      }

  /** Forgets the host key kept for [name], e.g. after the server was reinstalled. */
  fun forgetHostKey(name: String): Boolean =
      dataSource.connection.use {
        it.update("UPDATE servers SET host_key = NULL WHERE name = ?", name) > 0
      }

  private fun serverOf(row: ResultSet) =
      RemoteServer(
          name = row.getString("name"),
          host = row.getString("host"),
          port = row.getInt("port"),
          user = row.getString("user"),
          identityFile = row.getString("identity_file"),
          primary = row.getInt("is_primary") == 1,
          hostKey = row.getString("host_key"),
      )
}
