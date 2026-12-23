package genki.sentinel.auth

import go.crypto.rand.read
import go.crypto.subtle.constantTimeCompare
import go.encoding.base64.rawStdEncoding
import go.golang.org.x.crypto.argon2.idKey

// Spec: docs/spec/07-users-auth.md (Constraints). argon2id, t=3, m=64 MiB, p=2; PHC string
// $argon2id$v=19$m=65536,t=3,p=2$<salt b64>$<hash b64> (unpadded standard base64).
const val ARGON_TIME = 3
const val ARGON_MEMORY_KIB = 65536
const val ARGON_THREADS = 2
const val ARGON_KEY_LEN = 32
const val ARGON_SALT_LEN = 16

fun randomBytes(n: Int): ByteArray {
    val b = ByteArray(n)
    read(b) // crypto/rand: a failure is a GoError, thrown (no silent weak randomness)
    return b
}

fun hashPassword(password: String): String {
    val salt = randomBytes(ARGON_SALT_LEN)
    val key = derive(password, salt, ARGON_TIME, ARGON_MEMORY_KIB, ARGON_THREADS, ARGON_KEY_LEN)
    return "\$argon2id\$v=19\$m=" + ARGON_MEMORY_KIB + ",t=" + ARGON_TIME + ",p=" + ARGON_THREADS + "\$" +
        rawStdEncoding.encodeToString(salt) + "\$" + rawStdEncoding.encodeToString(key)
}

// Constant-time comparison of the derived key. A malformed or foreign encoding is simply false (after no work, but it only
// occurs for rows nobody wrote through hashPassword).
fun verifyPassword(password: String, encoded: String): Boolean {
    try {
        val parts = encoded.split("$")
        if (parts.size != 6 || parts[1] != "argon2id" || parts[2] != "v=19") return false
        var m = 0
        var t = 0
        var p = 0
        for (kv in parts[3].split(",")) {
            val eq = kv.indexOf("=")
            if (eq <= 0) return false
            val v = kv.substring(eq + 1).toInt()
            when (kv.substring(0, eq)) {
                "m" -> m = v
                "t" -> t = v
                "p" -> p = v
                else -> return false
            }
        }
        if (m < 8 || m > 1048576 || t < 1 || t > 16 || p < 1 || p > 64) return false
        val salt = rawStdEncoding.decodeString(parts[4])
        val want = rawStdEncoding.decodeString(parts[5])
        val got = derive(password, salt, t, m, p, want.size)
        return constantTimeCompare(got, want) == 1
    } catch (e: Exception) {
        return false
    }
}

// The work of one verification against a hash that cannot match: for unknown / disabled users, so that they cost the same as a wrong password.
fun verifyDummy(password: String) {
    derive(password, DUMMY_SALT, ARGON_TIME, ARGON_MEMORY_KIB, ARGON_THREADS, ARGON_KEY_LEN)
}

private val DUMMY_SALT = "genki-dummy-salt".toByteArray()

// Every argon2 run allocates m KiB (64 MiB): at most ARGON_PARALLEL run at once, the rest wait (a semaphore: a Chan with capacity).
// All hashing and verifying goes through here (login, dummy work, admin create, PATCH password).
const val ARGON_PARALLEL = 2
private val ARGON_GATE = Chan<Boolean>(ARGON_PARALLEL)

private fun derive(password: String, salt: ByteArray, t: Int, m: Int, p: Int, keyLen: Int): ByteArray {
    ARGON_GATE.send(true)
    try {
        return idKey(password.toByteArray(), salt, t.toUInt(), m.toUInt(), p.toUByte(), keyLen.toUInt())
    } finally {
        ARGON_GATE.receive()
    }
}
