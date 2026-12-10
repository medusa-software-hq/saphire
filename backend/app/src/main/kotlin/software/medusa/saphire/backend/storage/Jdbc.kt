package software.medusa.saphire.backend.storage

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.UUID
import javax.sql.DataSource

/** The time now, in milliseconds since the epoch, as SQLite tells it; how times are kept. */
const val nowMillis = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"

/** Reads a column of a UUID, which SQLite keeps as text. */
fun ResultSet.getUuid(column: String): UUID = UUID.fromString(getString(column))

/** Runs [block] in a transaction, committed if it returns and rolled back if it throws. */
fun <T> DataSource.transaction(block: (Connection) -> T): T = connection.use { connection ->
  connection.autoCommit = false
  var committed = false
  try {
    block(connection).also {
      connection.commit()
      committed = true
    }
  } finally {
    if (!committed) connection.rollback()
  }
}

/** Runs a statement, with [parameters] in place of its `?`s, giving how many rows it changed. */
fun Connection.update(sql: String, vararg parameters: Any?): Int =
    prepare(sql, parameters).use { it.executeUpdate() }

/** Runs a query, with [parameters] in place of its `?`s, reading each row it gives with [row]. */
fun <T> Connection.query(sql: String, vararg parameters: Any?, row: (ResultSet) -> T): List<T> =
    prepare(sql, parameters).use { statement ->
      statement.executeQuery().use { rows -> buildList { while (rows.next()) add(row(rows)) } }
    }

private fun Connection.prepare(sql: String, parameters: Array<out Any?>): PreparedStatement =
    prepareStatement(sql).apply {
      parameters.forEachIndexed { index, value ->
        when (value) {
          // A null is untyped; text suits every column a null goes to
          null -> setNull(index + 1, Types.VARCHAR)
          // SQLite has no UUID type; they're kept as text
          is UUID -> setString(index + 1, value.toString())
          else -> setObject(index + 1, value)
        }
      }
    }
