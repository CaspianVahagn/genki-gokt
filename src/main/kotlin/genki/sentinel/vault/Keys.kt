package genki.sentinel.vault

import genki.sentinel.auth.randomBytes
import go.crypto.hmac.equal
import go.crypto.hmac.new as hmacNew
import go.crypto.sha256.new as sha256New
import go.encoding.base64.stdEncoding
import go.os.FileMode
import go.os.O_CREATE
import go.os.O_EXCL
import go.os.O_WRONLY
import go.os.getenv
import go.os.openFile
import go.os.stat
import gokotlin.fs.readText

// Spec: docs/spec/06-vault.md (Envelope encryption, Boot). The master key (KEK) is 32 random bytes, kept as standard base64
// in the environment variable GENKI_MASTER_KEY or in the key file $GENKI_HOME/master.key (0600). It never goes into SQLite.
const val KEY_BYTES = 32
const val KEY_ENV = "GENKI_MASTER_KEY"
const val KEY_FILE_NAME = "master.key"
private const val CHECK_CONSTANT = "genki-vault-key-check-v1"

class VaultException(message: String) : Exception(message)

fun keyFilePath(home: String): String = home + "/" + KEY_FILE_NAME

fun newMasterKey(): ByteArray = randomBytes(KEY_BYTES)

fun encodeKey(key: ByteArray): String = stdEncoding.encodeToString(key)

// base64 of exactly 32 bytes (surrounding whitespace ignored). The message never contains the input.
fun decodeKey(text: String, source: String): ByteArray {
    val key: ByteArray
    try {
        key = stdEncoding.decodeString(text.trim())
    } catch (e: Exception) {
        throw VaultException(source + " is not valid base64")
    }
    if (key.size != KEY_BYTES) throw VaultException(source + " must be base64 of " + KEY_BYTES.toString() + " bytes")
    return key
}

// The key from the environment value (given, so tests need no setenv), else from the key file; null when there is none.
fun loadMasterKey(home: String, envValue: String): ByteArray? {
    if (envValue != "") return decodeKey(envValue, KEY_ENV)
    val path = keyFilePath(home)
    if (!fileExists(path)) return null
    return decodeKey(readText(path), path)
}

fun envKey(): String = getenv(KEY_ENV)

fun fileExists(path: String): Boolean {
    try {
        stat(path)
        return true
    } catch (e: Exception) {
        return false
    }
}

// Creates the file 0600; never overwrites (O_EXCL), a second key file over a live one would lose the secrets.
fun writeKeyFile(path: String, key: ByteArray) {
    val f = openFile(path, O_WRONLY or O_CREATE or O_EXCL, FileMode("600".toInt(8)))
    try {
        f.write((encodeKey(key) + "\n").toByteArray())
    } finally {
        f.close()
    }
}

// HMAC-SHA256 of a constant under the key: stored in kek_version.check_value to tell a wrong key from the right one without storing it.
fun checkValue(key: ByteArray): ByteArray {
    val mac = hmacNew({ sha256New() }, key)
    mac.write(CHECK_CONSTANT.toByteArray())
    return mac.sum(null)
}

fun checkMatches(key: ByteArray, stored: ByteArray): Boolean = equal(checkValue(key), stored)
