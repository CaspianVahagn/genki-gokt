@file:GoBlankImport("modernc.org/sqlite")

package genki.sentinel.store

import go.database.sql.*
import go.embed.FS
import gokotlin.GoBlankImport
import gokotlin.GoEmbed
import gokotlin.embedded
import gokotlin.fs.readText
import gokotlin.sql.*

// Spec: docs/spec/11-data-model.md, D12-D14. Migrations are src/main/resources/migrations/NNN_name.sql.
@GoEmbed("migrations")
val migrationFiles: FS = embedded()

class StoreException(message: String) : Exception(message)

// One SQLite file, WAL, FK enforcement. The pragmas go in the DSN (`_pragma=`) because database/sql pools
// connections and a plain `PRAGMA foreign_keys=ON` would only reach one of them.
class Store(val db: DB, val migrationsApplied: Int) {
    fun close() {
        db.close()
    }

    // Single-value query helper, e.g. pragma lookups: first column of first row as string.
    fun queryString(sql: String): String = db.queryValueOrNull<String>(sql) ?: ""

    fun tableNames(): List<String> =
        db.queryAll("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name") {
            var n = ""
            scan(ptr(n))
            n
        }
}

fun openStore(path: String): Store {
    val dsn = "file:" + path + "?_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)"
    val db = open("sqlite", dsn)
    try {
        db.ping()
        val applied = migrate(db, migrationFiles)
        return Store(db, applied)
    } catch (e: Exception) {
        db.close()
        throw e
    }
}

// Applies every migration newer than schema_version, all in one transaction. Returns how many were applied.
fun migrate(db: DB, files: FS): Int = db.transaction {
    exec("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)")
    val current = queryValue<Long>("SELECT COALESCE(MAX(version), 0) FROM schema_version")
    val names = mutableListOf<String>()
    for (e in files.readDir("migrations")) names.add(e.name())
    names.sort()
    var applied = 0
    for (name in names) {
        if (!name.endsWith(".sql")) continue
        val us = name.indexOf("_")
        if (us <= 0) throw StoreException("bad migration name: " + name)
        val version = name.substring(0, us).toLong()
        if (version <= current) continue
        exec(files.readText("migrations/" + name))
        exec("INSERT INTO schema_version (version) VALUES (?)", version)
        applied++
    }
    applied
}
