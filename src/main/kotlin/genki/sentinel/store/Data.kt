package genki.sentinel.store

import gokotlin.sql.*

// Plain key/value config data, scope global (repo null) or repo. Spec: docs/spec/06-vault.md "Data store".
class DataEntry(val id: Long, val scopeRepoId: Long?, val key: String, val value: String)

class DataRepo(private val store: Store) {
    // Create or replace.
    fun put(scopeRepoId: Long?, key: String, value: String) {
        store.db.exec(
            "INSERT INTO data_entry (scope_repo_id, key, value) VALUES (?, ?, ?) ON CONFLICT (key, ifnull(scope_repo_id, 0)) DO UPDATE SET value = excluded.value",
            scopeRepoId, key, value,
        )
    }

    fun get(scopeRepoId: Long?, key: String): String? {
        return store.db.queryValueOrNull<String>("SELECT value FROM data_entry WHERE key = ? AND ifnull(scope_repo_id, 0) = ?", key, scopeRepoId ?: 0L)
    }

    // What a run of repoId reads for the key: the repo's entry overrides the global one (spec 06).
    fun resolve(repoId: Long, key: String): String? = get(repoId, key) ?: get(null, key)

    fun delete(scopeRepoId: Long?, key: String): Boolean {
        val res = store.db.exec("DELETE FROM data_entry WHERE key = ? AND ifnull(scope_repo_id, 0) = ?", key, scopeRepoId ?: 0L)
        return res.rowsAffected() > 0L
    }

    // The entries of one scope, newest id first with an exclusive id cursor.
    fun list(scopeRepoId: Long?, limit: Long, before: Long?): List<DataEntry> {
        return store.db.queryAll(
            "SELECT id, key, value FROM data_entry WHERE ifnull(scope_repo_id, 0) = ? AND id < ? ORDER BY id DESC LIMIT ?",
            scopeRepoId ?: 0L, before ?: Long.MAX_VALUE, limit,
        ) {
            var id = 0L
            var k = ""
            var v = ""
            scan(ptr(id), ptr(k), ptr(v))
            DataEntry(id, scopeRepoId, k, v)
        }
    }
}
