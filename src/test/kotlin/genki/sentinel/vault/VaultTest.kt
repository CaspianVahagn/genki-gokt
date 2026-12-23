package genki.sentinel.vault

import genki.sentinel.store.KekRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.Store
import genki.sentinel.store.openStore
import genki.sentinel.store.withTestStore
import go.os.mkdirTemp
import go.os.readFile
import go.os.remove
import go.os.removeAll
import go.os.stat
import kotlin.test.*

private const val PLAIN = "correct-horse-battery-staple-7f3a"

private fun failsWith(part: String, block: () -> Unit) {
    try {
        block()
    } catch (e: VaultException) {
        assertTrue((e.message ?: "").contains(part), "message was: " + e.message)
        return
    }
    fail("expected a VaultException containing: " + part)
}

@Test
fun roundTripAndReplace() = withTestStore { store, dir ->
    val v = bootVault(store, dir, "").vault
    val meta = v.put("deploy-key", null, PLAIN)
    assertEquals(PLAIN, v.reveal(meta.id))
    assertEquals(1L, meta.kekVersion)
    val again = v.put("deploy-key", null, "second value")
    assertEquals(meta.id, again.id) // replaced, not duplicated
    assertEquals("second value", v.reveal(meta.id))
    // the same name in a repo scope is another secret
    store.db.exec("INSERT INTO repo (name, url) VALUES ('r', 'u')")
    val scoped = v.put("deploy-key", 1L, "repo value")
    assertTrue(scoped.id != meta.id)
    assertEquals("repo value", v.reveal(scoped.id))
    assertEquals("second value", v.reveal(meta.id))
    assertEquals(2, SecretRepo(store).list(10L, null).size)
    // a ciphertext is not deterministic: two seals of one value differ
    val a = SecretRepo(store).load(meta.id)!!.ciphertext
    v.put("deploy-key", null, "second value")
    val b = SecretRepo(store).load(meta.id)!!.ciphertext
    assertFalse(a.contentEquals(b))
}

@Test
fun plaintextAndKeyNeverInTheDatabaseFiles() = withTestStore { store, dir ->
    val boot = bootVault(store, dir, "")
    boot.vault.put("api-token", null, PLAIN)
    val key = readFile(boot.generatedKeyPath!!).decodeToString().trim()
    store.db.exec("PRAGMA wal_checkpoint(FULL)")
    for (suffix in listOf("", "-wal")) {
        val path = dir + "/genki.db" + suffix
        val bytes = try {
            readFile(path)
        } catch (e: Exception) {
            ByteArray(0)
        }
        val text = bytes.decodeToString()
        assertFalse(text.contains(PLAIN), "plaintext found in " + path)
        assertFalse(text.contains(key), "master key found in " + path)
    }
}

@Test
fun tamperedCiphertextWrappedDekAndAadFail() = withTestStore { store, dir ->
    val v = bootVault(store, dir, "").vault
    val repo = SecretRepo(store)
    val s = v.put("one", null, PLAIN)
    val other = v.put("two", null, "other value")

    // flipped ciphertext bit
    val row = repo.load(s.id)!!
    val bad = row.ciphertext.copyOf()
    bad[0] = (bad[0].toInt() xor 1).toByte()
    store.db.exec("UPDATE secret SET ciphertext = ? WHERE id = ?", bad, s.id)
    failsWith("decryption failed") { v.reveal(s.id) }
    store.db.exec("UPDATE secret SET ciphertext = ? WHERE id = ?", row.ciphertext, s.id)
    assertEquals(PLAIN, v.reveal(s.id))

    // flipped wrapped DEK bit
    val wd = row.wrappedDek.copyOf()
    wd[wd.size - 1] = (wd[wd.size - 1].toInt() xor 1).toByte()
    store.db.exec("UPDATE secret SET wrapped_dek = ? WHERE id = ?", wd, s.id)
    failsWith("decryption failed") { v.reveal(s.id) }
    store.db.exec("UPDATE secret SET wrapped_dek = ? WHERE id = ?", row.wrappedDek, s.id)

    // wrong AAD: the secret is renamed under its ciphertext
    store.db.exec("UPDATE secret SET name = 'renamed' WHERE id = ?", s.id)
    failsWith("decryption failed") { v.reveal(s.id) }
    store.db.exec("UPDATE secret SET name = 'one' WHERE id = ?", s.id)
    assertEquals(PLAIN, v.reveal(s.id))

    // wrong AAD: the whole encrypted payload of another secret moved into this row (id differs)
    val o = repo.load(other.id)!!
    store.db.exec("UPDATE secret SET ciphertext = ?, nonce = ?, wrapped_dek = ? WHERE id = ?", o.ciphertext, o.nonce, o.wrappedDek, s.id)
    failsWith("decryption failed") { v.reveal(s.id) }
}

@Test
fun wrongKekFails() = withTestStore { store, dir ->
    val v = bootVault(store, dir, "").vault
    val s = v.put("one", null, PLAIN)
    val stranger = Vault(SecretRepo(store), newMasterKey(), 1L)
    failsWith("decryption failed") { stranger.reveal(s.id) }
}

@Test
fun secretNamesAreValidated() = withTestStore { store, dir ->
    val v = bootVault(store, dir, "").vault
    for (ok in listOf("a", "A", "DEMO_TOKEN", "0x", "deploy-key", "a.b_c-d", "a".repeat(64))) assertTrue(validSecretName(ok), ok)
    for (bad in listOf("", "-a", ".a", "_a", "a b", "a/b", "a:b", "a".repeat(65), "ä")) assertFalse(validSecretName(bad), bad)
    failsWith("invalid secret name") { v.put("Bad Name", null, "x") }
}

@Test
fun bootFreshWritesKeyFile0600AndRestartUnlocks() = withTestStore { store, dir ->
    assertNull(KekRepo(store).current())
    val first = bootVault(store, dir, "")
    val path = dir + "/master.key"
    assertEquals(path, first.generatedKeyPath)
    assertEquals("600".toInt(8), stat(path).mode().perm().toInt())
    assertEquals(1L, KekRepo(store).current()!!.version)
    val s = first.vault.put("one", null, PLAIN)

    val second = bootVault(store, dir, "")
    assertNull(second.generatedKeyPath) // printed once only
    assertEquals(PLAIN, second.vault.reveal(s.id))
}

@Test
fun bootWithoutKeyOnInitializedVaultIsLocked() = withTestStore { store, dir ->
    val first = bootVault(store, dir, "")
    remove(first.generatedKeyPath!!)
    failsWith("vault locked") { bootVault(store, dir, "") }
    // nothing was generated behind our back
    assertFalse(fileExists(dir + "/master.key"))
}

@Test
fun bootWithOtherKeyIsWrongKey() = withTestStore { store, dir ->
    bootVault(store, dir, "")
    failsWith("wrong key") { bootVault(store, dir, encodeKey(newMasterKey())) }
    // a key file with another key
    remove(dir + "/master.key")
    writeKeyFile(dir + "/master.key", newMasterKey())
    failsWith("wrong key") { bootVault(store, dir, "") }
    // an unusable env value is rejected without echoing it
    failsWith(KEY_ENV) { bootVault(store, dir, "not-base64-!!") }
    failsWith("32 bytes") { bootVault(store, dir, encodeKey(ByteArray(16))) }
}

@Test
fun envKeyUnlocksAndInitializesFreshVault() = withTestStore { store, dir ->
    val key = newMasterKey()
    val boot = bootVault(store, dir, encodeKey(key))
    assertNull(boot.generatedKeyPath)
    assertFalse(fileExists(dir + "/master.key"))
    val s = boot.vault.put("one", null, PLAIN)
    assertEquals(PLAIN, bootVault(store, dir, encodeKey(key)).vault.reveal(s.id))
}

@Test
fun rotateRewrapsEverySecretUnderTheNewKey() = withTestStore { store, dir ->
    val oldBoot = bootVault(store, dir, "")
    val oldKey = decodeKey(readFile(oldBoot.generatedKeyPath!!).decodeToString(), "key file")
    val v = oldBoot.vault
    val ids = mutableListOf<Long>()
    for (n in 1..3) ids.add(v.put("secret-" + n.toString(), null, "value-" + n.toString()).id)
    val before = SecretRepo(store).load(ids[0])!!

    val newKey = newMasterKey()
    val res = rotateKek(store, oldKey, newKey)
    assertEquals(2L, res.version)
    assertEquals(3L, res.secrets)
    assertEquals(2L, KekRepo(store).current()!!.version)
    assertEquals("1", store.queryString("SELECT COUNT(*) FROM kek_version WHERE current = 1"))
    assertEquals("2", store.queryString("SELECT COUNT(*) FROM kek_version"))
    assertEquals("3", store.queryString("SELECT COUNT(*) FROM secret WHERE kek_version = 2"))
    val after = SecretRepo(store).load(ids[0])!!
    assertFalse(before.wrappedDek.contentEquals(after.wrappedDek))
    assertTrue(before.ciphertext.contentEquals(after.ciphertext)) // only the DEK wrap changed, the values are not re-encrypted

    // the new key unlocks and decrypts all
    val fresh = bootVault(store, dir, encodeKey(newKey)).vault
    assertEquals(2L, fresh.kekVersion)
    for (n in 1..3) assertEquals("value-" + n.toString(), fresh.reveal(ids[n - 1]))
    // the old key no longer passes the check, and the stale in-memory vault cannot read
    failsWith("wrong key") { bootVault(store, dir, encodeKey(oldKey)) }
    failsWith("another key version") { v.reveal(ids[0]) }
    // new secrets after a rotation are written under version 2
    assertEquals(2L, fresh.put("secret-4", null, "x").kekVersion)
}

@Test
fun rotateIsAtomicAndChecksTheOldKey() = withTestStore { store, dir ->
    val boot = bootVault(store, dir, "")
    val oldKey = decodeKey(readFile(boot.generatedKeyPath!!).decodeToString(), "key file")
    val ids = mutableListOf<Long>()
    for (n in 1..3) ids.add(boot.vault.put("secret-" + n.toString(), null, "value-" + n.toString()).id)

    failsWith("wrong key") { rotateKek(store, newMasterKey(), newMasterKey()) }
    failsWith("same as the old") { rotateKek(store, oldKey, oldKey) }

    // the third secret cannot be unwrapped: the rotation must leave everything as it was
    store.db.exec("UPDATE secret SET wrapped_dek = ? WHERE id = ?", ByteArray(40), ids[2])
    failsWith("decryption failed") { rotateKek(store, oldKey, newMasterKey()) }
    assertEquals(1L, KekRepo(store).current()!!.version)
    assertEquals("1", store.queryString("SELECT COUNT(*) FROM kek_version"))
    assertEquals("3", store.queryString("SELECT COUNT(*) FROM secret WHERE kek_version = 1"))
    assertEquals("value-1", bootVault(store, dir, "").vault.reveal(ids[0]))
}
