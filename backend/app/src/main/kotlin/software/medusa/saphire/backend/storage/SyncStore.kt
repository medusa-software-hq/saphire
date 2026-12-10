package software.medusa.saphire.backend.storage

import io.micronaut.serde.annotation.Serdeable
import javax.sql.DataSource

/** A repository's last sync to a server from [source], at [syncedAt] (ms since the epoch). */
@Serdeable data class Sync(val source: String, val syncedAt: Long)

/**
 * When each repository was last synced to each server, from each other server. Saphire keeps this
 * itself, as a sync leaves no mark of its time on the server it went to.
 */
class SyncStore(private val dataSource: DataSource) {
  /** Notes that [repo] was synced to [server] from [source] just now. */
  fun record(server: String, repo: String, source: String) {
    dataSource.connection.use {
      it.update(
          "INSERT INTO syncs (server, repo, source) VALUES (?, ?, ?) " +
              "ON CONFLICT (server, repo, source) DO UPDATE SET synced_at = $nowMillis",
          server,
          repo,
          source,
      )
    }
  }

  /** The last syncs to [server], by repository, the latest first. */
  fun syncsTo(server: String): Map<String, List<Sync>> =
      dataSource.connection.use { connection ->
        connection
            .query(
                "SELECT repo, source, synced_at FROM syncs WHERE server = ? " +
                    "ORDER BY synced_at DESC",
                server,
            ) {
              it.getString("repo") to Sync(it.getString("source"), it.getLong("synced_at"))
            }
            .groupBy({ it.first }, { it.second })
      }
}
