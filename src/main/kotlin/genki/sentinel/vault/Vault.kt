package genki.sentinel.vault

import genki.sentinel.auth.randomBytes
import genki.sentinel.store.KekRepo
import genki.sentinel.store.SealedSecret
import genki.sentinel.store.SecretMeta
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.Store
import go.crypto.aes.newCipher
import go.crypto.cipher.newGCM
import go.regexp.mustCompile

// Envelope encryption. Spec: docs/spec/06-vault.md. Per secret a random 32-byte DEK; the value is sealed with AES-256-GCM under the DEK
// (AAD = "<secret id>:<name>"), the DEK is sealed under the KEK (AAD = "dek:<secret id>:<name>"), stored as nonce || sealed.
// The AAD binds a ciphertext to its row: swapping or renaming rows makes the open fail.
const val SECRET_NAME_PATTERN = "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}\$"
private val NAME_RE = mustCompile(SECRET_NAME_PATTERN)

// GK-077 (positive): go.regexp is usable as it is for the name check; the cost is only that Kotlin's Regex / matches() are not available.
fun validSecretName(name: String): Boolean = NAME_RE.matchString(name)

private fun valueAad(id: Long, name: String): ByteArray = (id.toString() + ":" + name).toByteArray()

private fun dekAad(id: Long, name: String): ByteArray = ("dek:" + id.toString() + ":" + name).toByteArray()

// Seals plaintext under key with a fresh random nonce: (nonce, ciphertext+tag).
private fun gcmSeal(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
    val gcm = newGCM(newCipher(key))
    val nonce = randomBytes(gcm.nonceSize())
    return Pair(nonce, gcm.seal(null, nonce, plaintext, aad))
}

// A failed open (wrong key, wrong AAD, tampering) throws VaultException("decryption failed"); the Go error text carries no secret data,
// but is not forwarded either.
private fun gcmOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray {
    try {
        val gcm = newGCM(newCipher(key))
        return gcm.open(null, nonce, sealed, aad)
    } catch (e: Exception) {
        throw VaultException("decryption failed")
    }
}

private fun wrapDek(kek: ByteArray, dek: ByteArray, id: Long, name: String): ByteArray {
    val (nonce, sealed) = gcmSeal(kek, dek, dekAad(id, name))
    return nonce + sealed
}

private fun unwrapDek(kek: ByteArray, wrapped: ByteArray, id: Long, name: String): ByteArray {
    val n = newGCM(newCipher(kek)).nonceSize()
    if (wrapped.size <= n) throw VaultException("decryption failed")
    return gcmOpen(kek, wrapped.copyOfRange(0, n), wrapped.copyOfRange(n, wrapped.size), dekAad(id, name))
}

// The unlocked vault: the KEK of the current version in memory. Created by bootVault.
class Vault(private val secrets: SecretRepo, private val kek: ByteArray, val kekVersion: Long) {
    // Create or replace the secret (name, scope). The name must match SECRET_NAME_PATTERN. The value is never returned.
    fun put(name: String, scopeRepoId: Long?, value: String): SecretMeta {
        if (!validSecretName(name)) throw VaultException("invalid secret name")
        return secrets.put(name, scopeRepoId, kekVersion) { id ->
            val dek = randomBytes(KEY_BYTES)
            try {
                val (nonce, ct) = gcmSeal(dek, value.toByteArray(), valueAad(id, name))
                SealedSecret(ct, nonce, wrapDek(kek, dek, id, name))
            } finally {
                dek.fill(0)
            }
        }
    }

    // The plaintext of the secret. Only the run path (P4-03) and tests call this; no REST route does.
    fun reveal(secretId: Long): String {
        val row = secrets.load(secretId) ?: throw VaultException("no such secret")
        if (row.meta.kekVersion != kekVersion) throw VaultException("secret is wrapped under another key version")
        val dek = unwrapDek(kek, row.wrappedDek, row.meta.id, row.meta.name)
        try {
            return gcmOpen(dek, row.nonce, row.ciphertext, valueAad(row.meta.id, row.meta.name)).decodeToString()
        } finally {
            dek.fill(0)
        }
    }
}

// generatedKeyPath: set when the boot created the key file (the caller prints the path, once).
class VaultBoot(val vault: Vault, val generatedKeyPath: String?)

// Boot (spec 06 flowchart). envValue = GENKI_MASTER_KEY.
// key present: the check value must match the stored one, else "wrong key"; not initialized yet: the key initializes the vault.
// no key: not initialized -> generate, write $home/master.key 0600; initialized -> "vault locked".
fun bootVault(store: Store, home: String, envValue: String): VaultBoot {
    val keks = KekRepo(store)
    val secrets = SecretRepo(store)
    val current = keks.current()
    val key = loadMasterKey(home, envValue)
    if (key == null) {
        if (current != null) {
            throw VaultException("vault locked: no master key; set " + KEY_ENV + " or restore " + keyFilePath(home))
        }
        val fresh = newMasterKey()
        val path = keyFilePath(home)
        writeKeyFile(path, fresh)
        keks.initialize(checkValue(fresh))
        return VaultBoot(Vault(secrets, fresh, 1L), path)
    }
    if (current == null) {
        keks.initialize(checkValue(key))
        return VaultBoot(Vault(secrets, key, 1L), null)
    }
    if (!checkMatches(key, current.checkValue)) throw VaultException("wrong key: the master key does not match this database")
    return VaultBoot(Vault(secrets, key, current.version), null)
}

class RotateResult(val version: Long, val secrets: Long)

// KEK rotation (spec 06): oldKey must be the current key. All DEKs are re-wrapped under newKey and the new version becomes current in one transaction.
fun rotateKek(store: Store, oldKey: ByteArray, newKey: ByteArray): RotateResult {
    val keks = KekRepo(store)
    val current = keks.current() ?: throw VaultException("vault is not initialized, nothing to rotate")
    if (!checkMatches(oldKey, current.checkValue)) throw VaultException("wrong key: the old master key does not match this database")
    if (oldKey.contentEquals(newKey)) throw VaultException("the new key is the same as the old one")
    val next = current.version + 1
    val n = SecretRepo(store).rotate(next, checkValue(newKey)) { row ->
        val dek = unwrapDek(oldKey, row.wrappedDek, row.meta.id, row.meta.name)
        try {
            wrapDek(newKey, dek, row.meta.id, row.meta.name)
        } finally {
            dek.fill(0)
        }
    }
    return RotateResult(next, n)
}
