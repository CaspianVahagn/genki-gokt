package genki.sentinel.store

import go.database.sql.Rows
import go.time.now
import gokotlin.sql.*

// Secret rows. The metadata never carries the encrypted columns; SecretRow (only for the vault) does. Spec: docs/spec/06-vault.md, 11-data-model.md.
class SecretMeta(val id: Long, val name: String, val scopeRepoId: Long?, val kekVersion: Long, val updatedAt: Long)

class SecretRow(val meta: SecretMeta, val ciphertext: ByteArray, val nonce: ByteArray, val wrappedDek: ByteArray)

// What the vault produces for a secret: the encrypted value, its nonce and the wrapped DEK.
class SealedSecret(val ciphertext: ByteArray, val nonce: ByteArray, val wrappedDek: ByteArray)

class KekRow(val version: Long, val checkValue: ByteArray, val current: Boolean, val createdAt: Long)

class SecretRepo(private val store: Store) {
    // Create or replace the value of (name, scope). seal gets the secret id (the AAD of the encryption contains it) and runs inside the
    // transaction: a new row is inserted empty first to learn its id, and rolls back with everything else when sealing fails.
    fun put(name: String, scopeRepoId: Long?, kekVersion: Long, seal: (Long) -> SealedSecret): SecretMeta {
        val ts = now().unixMilli()
        return store.db.transaction {
            var id = queryValueOrNull<Long>("SELECT id FROM secret WHERE name = ? AND ifnull(scope_repo_id, 0) = ?", name, scopeRepoId ?: 0L) ?: 0L
            if (id == 0L) {
                id = exec(
                    "INSERT INTO secret (name, scope_repo_id, ciphertext, nonce, wrapped_dek, kek_version, updated_at) VALUES (?, ?, x'', x'', x'', ?, ?)",
                    name, scopeRepoId, kekVersion, ts,
                ).lastInsertId()
            }
            val s = seal(id)
            exec(
                "UPDATE secret SET ciphertext = ?, nonce = ?, wrapped_dek = ?, kek_version = ?, updated_at = ? WHERE id = ?",
                s.ciphertext, s.nonce, s.wrappedDek, kekVersion, ts, id,
            )
            SecretMeta(id, name, scopeRepoId, kekVersion, ts)
        }
    }

    fun get(name: String, scopeRepoId: Long?): SecretMeta? {
        val l = meta(META_COLUMNS + " WHERE name = ? AND ifnull(scope_repo_id, 0) = ?", name, scopeRepoId ?: 0L)
        return if (l.isEmpty()) null else l[0]
    }

    fun byId(id: Long): SecretMeta? {
        val l = meta(META_COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    // Newest id first with an exclusive id cursor.
    fun list(limit: Long, before: Long?): List<SecretMeta> =
        meta(META_COLUMNS + " WHERE id < ? ORDER BY id DESC LIMIT ?", before ?: Long.MAX_VALUE, limit)

    fun delete(name: String, scopeRepoId: Long?): Boolean {
        val res = store.db.exec("DELETE FROM secret WHERE name = ? AND ifnull(scope_repo_id, 0) = ?", name, scopeRepoId ?: 0L)
        return res.rowsAffected() > 0L
    }

    // The encrypted columns of one secret, for the vault only.
    fun load(id: Long): SecretRow? {
        return store.db.queryFirstOrNull(ROW_COLUMNS + " WHERE id = ?", id) { readRow(this) }
    }

    // The secret a run of repoId may use under this name: the repo-scoped one first, then the global one; only when bound to the repo
    // (spec 06 "Secret request from a run"). null: no binding.
    fun boundFor(repoId: Long, name: String): SecretMeta? {
        val l = meta(
            META_COLUMNS + " WHERE name = ? AND (scope_repo_id = ? OR scope_repo_id IS NULL) AND id IN (SELECT secret_id FROM secret_binding WHERE repo_id = ?) " +
                "ORDER BY scope_repo_id IS NULL LIMIT 1",
            name, repoId, repoId,
        )
        return if (l.isEmpty()) null else l[0]
    }

    // The secrets bound to the repo.
    fun boundList(repoId: Long): List<SecretMeta> =
        meta(META_COLUMNS + " WHERE id IN (SELECT secret_id FROM secret_binding WHERE repo_id = ?) ORDER BY name", repoId)

    // The secret a maintainer of repoId binds under this name: the repo-scoped one first, then the global one. Another repo's scoped secret never matches.
    fun bindableByName(repoId: Long, name: String): SecretMeta? = get(name, repoId) ?: get(name, null)

    // Global secrets plus the repo's scoped ones, each with whether it is bound to the repo.
    fun bindable(repoId: Long): List<Pair<SecretMeta, Boolean>> {
        val bound = boundList(repoId).map { it.id }.toSet()
        val all = meta(META_COLUMNS + " WHERE scope_repo_id IS NULL OR scope_repo_id = ? ORDER BY name, scope_repo_id IS NULL", repoId)
        return all.map { Pair(it, bound.contains(it.id)) }
    }

    fun bind(repoId: Long, secretId: Long) {
        store.db.exec("INSERT OR IGNORE INTO secret_binding (repo_id, secret_id) VALUES (?, ?)", repoId, secretId)
    }

    fun unbind(repoId: Long, secretId: Long): Boolean {
        val res = store.db.exec("DELETE FROM secret_binding WHERE repo_id = ? AND secret_id = ?", repoId, secretId)
        return res.rowsAffected() > 0L
    }

    // KEK rotation (spec 06): in ONE transaction every secret's wrapped DEK is replaced by rewrap(row), the new kek_version row becomes
    // current (the old one is kept, not current) and every secret points to it. Any failure rolls everything back.
    fun rotate(newVersion: Long, newCheck: ByteArray, rewrap: (SecretRow) -> ByteArray): Long {
        val ts = now().unixMilli()
        return store.db.transaction {
            exec("UPDATE kek_version SET current = 0")
            exec("INSERT INTO kek_version (version, check_value, current, created_at) VALUES (?, ?, 1, ?)", newVersion, newCheck, ts)
            val all = queryAll(ROW_COLUMNS + " ORDER BY id") { readRow(this) }
            for (row in all) {
                exec("UPDATE secret SET wrapped_dek = ?, kek_version = ? WHERE id = ?", rewrap(row), newVersion, row.meta.id)
            }
            all.size.toLong()
        }
    }

    private fun meta(sql: String, vararg args: Any?): List<SecretMeta> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var name = ""
            var scope: Long? = null
            var kek = 0L
            var at = 0L
            scan(ptr(id), ptr(name), ptr(scope), ptr(kek), ptr(at))
            SecretMeta(id, name, scope, kek, at)
        }
    }

    private fun readRow(rows: Rows): SecretRow {
        var id = 0L
        var name = ""
        var scope: Long? = null
        var kek = 0L
        var at = 0L
        var ct = ByteArray(0)
        var nonce = ByteArray(0)
        var wrapped = ByteArray(0)
        rows.scan(ptr(id), ptr(name), ptr(scope), ptr(kek), ptr(at), ptr(ct), ptr(nonce), ptr(wrapped))
        return SecretRow(SecretMeta(id, name, scope, kek, at), ct, nonce, wrapped)
    }
}

private const val META_COLUMNS = "SELECT id, name, scope_repo_id, kek_version, updated_at FROM secret"
private const val ROW_COLUMNS = "SELECT id, name, scope_repo_id, kek_version, updated_at, ciphertext, nonce, wrapped_dek FROM secret"

class KekRepo(private val store: Store) {
    // The row of the current key version, or null while the vault is not initialized.
    fun current(): KekRow? {
        val l = query("WHERE current = 1")
        return if (l.isEmpty()) null else l[0]
    }

    fun get(version: Long): KekRow? {
        return store.db.queryFirstOrNull("SELECT version, check_value, current, created_at FROM kek_version WHERE version = ?", version) { read(this) }
    }

    // The first key version: the vault is initialized from now on.
    fun initialize(checkValue: ByteArray): KekRow {
        val ts = now().unixMilli()
        store.db.exec("INSERT INTO kek_version (version, check_value, current, created_at) VALUES (1, ?, 1, ?)", checkValue, ts)
        return KekRow(1L, checkValue, true, ts)
    }

    private fun query(where: String): List<KekRow> {
        return store.db.queryAll("SELECT version, check_value, current, created_at FROM kek_version " + where + " ORDER BY version") { read(this) }
    }

    private fun read(rows: Rows): KekRow {
        var version = 0L
        var check = ByteArray(0)
        var cur = 0L
        var at = 0L
        rows.scan(ptr(version), ptr(check), ptr(cur), ptr(at))
        return KekRow(version, check, cur != 0L, at)
    }
}

// One audit_event row. actor = user:<name> | run:<id> | plugin:<name>. secretName survives the deletion of the secret (secretId is then null).
class AuditEvent(
    val id: Long,
    val actor: String,
    val action: String,
    val secretId: Long?,
    val secretName: String,
    val repoId: Long?,
    val outcome: String,
    val at: Long,
)

class AuditRepo(private val store: Store) {
    fun append(actor: String, action: String, secretId: Long?, secretName: String, repoId: Long?, outcome: String) {
        store.db.exec(
            "INSERT INTO audit_event (actor, action, secret_id, secret_name, repo_id, outcome, at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            actor, action, secretId, secretName, repoId, outcome, now().unixMilli(),
        )
    }

    // Newest first with an exclusive id cursor.
    fun list(limit: Long, before: Long?): List<AuditEvent> {
        return store.db.queryAll(
            "SELECT id, actor, action, secret_id, secret_name, repo_id, outcome, at FROM audit_event WHERE id < ? ORDER BY id DESC LIMIT ?",
            before ?: Long.MAX_VALUE, limit,
        ) {
            var id = 0L
            var actor = ""
            var action = ""
            var sid: Long? = null
            var sname = ""
            var rid: Long? = null
            var outcome = ""
            var at = 0L
            scan(ptr(id), ptr(actor), ptr(action), ptr(sid), ptr(sname), ptr(rid), ptr(outcome), ptr(at))
            AuditEvent(id, actor, action, sid, sname, rid, outcome, at)
        }
    }
}
