package genki.sentinel.auth

import genki.sentinel.store.withTestStore
import genki.sentinel.store.Store
import genki.sentinel.store.TokenRepo
import genki.sentinel.store.UserRepo
import genki.sentinel.store.openStore
import go.os.mkdirTemp
import go.os.readFile
import go.os.removeAll
import kotlin.test.*

@Test
fun hashVerifyRoundTrip() {
    val h = hashPassword("correct horse")
    assertTrue(h.startsWith("\$argon2id\$v=19\$m=65536,t=3,p=2\$"), h)
    assertTrue(verifyPassword("correct horse", h))
    assertFalse(verifyPassword("correct horsf", h))
    assertFalse(verifyPassword("", h))
    assertNotEquals(h, hashPassword("correct horse"), "every hash has its own salt")
}

@Test
fun malformedHashesVerifyFalse() {
    assertFalse(verifyPassword("x", ""))
    assertFalse(verifyPassword("x", "plain"))
    assertFalse(verifyPassword("x", "\$argon2id\$v=19\$m=1,t=1,p=1\$AAAA\$AAAA"))
    assertFalse(verifyPassword("x", "\$argon2id\$v=19\$m=65536,t=3,p=2\$!!!\$!!!"))
}

@Test
fun tokenLifecycleLoginAuthenticateRevoke() {
    withTestStore { s, _ ->
        val users = UserRepo(s)
        users.create("alice", hashPassword("pw1"), true)
        val svc = TokenService(users, TokenRepo(s))
        val issued = svc.login("Alice", "pw1", "laptop")!! // usernames are case-insensitive
        assertTrue(issued.token.startsWith("gk_"))
        assertEquals(46, issued.token.length) // gk_ + 43 chars of unpadded base64url (32 bytes)
        assertEquals("alice", svc.authenticate(issued.token)!!.user.username)
        assertNull(svc.authenticate("gk_nope"))
        assertNull(svc.authenticate("not-a-token"))
        assertTrue(svc.revoke(issued.token))
        assertNull(svc.authenticate(issued.token))
        assertFalse(svc.revoke(issued.token))
    }
}

@Test
fun wrongPasswordUnknownAndDisabledUsersGetNoToken() {
    withTestStore { s, _ ->
        val users = UserRepo(s)
        val u = users.create("bob", hashPassword("pw"))
        val svc = TokenService(users, TokenRepo(s))
        assertNull(svc.login("bob", "wrong", ""))
        assertNull(svc.login("nobody", "pw", ""))
        val issued = svc.login("bob", "pw", "")!!
        users.setDisabled(u.id, true)
        assertNull(svc.login("bob", "pw", ""))
        assertNull(svc.authenticate(issued.token), "a disabled user's token stops working")
    }
}

@Test
fun expiredTokenIsRejected() {
    withTestStore { s, _ ->
        val users = UserRepo(s)
        users.create("carol", hashPassword("pw"))
        var clock = 1_000_000L
        val svc = TokenService(users, TokenRepo(s), { clock })
        val issued = svc.login("carol", "pw", "short", 1_000_000L + 5000)!!
        assertNotNull(svc.authenticate(issued.token))
        clock = 1_000_000L + 5000 // expires_at is exclusive
        assertNull(svc.authenticate(issued.token))
    }
}

@Test
fun lastUsedAtIsWrittenAtMostOncePerMinute() {
    withTestStore { s, _ ->
        val users = UserRepo(s)
        users.create("dave", hashPassword("pw"))
        val tokens = TokenRepo(s)
        var clock = 10_000_000L
        val svc = TokenService(users, tokens, { clock })
        val issued = svc.login("dave", "pw", "")!!
        val hash = sha256Hex(issued.token)
        assertNull(tokens.byHash(hash)!!.lastUsedAt)
        svc.authenticate(issued.token)
        assertEquals(10_000_000L, tokens.byHash(hash)!!.lastUsedAt)
        clock += 59_999
        svc.authenticate(issued.token)
        assertEquals(10_000_000L, tokens.byHash(hash)!!.lastUsedAt, "within the minute: no write")
        clock += 1
        svc.authenticate(issued.token)
        assertEquals(10_060_000L, tokens.byHash(hash)!!.lastUsedAt)
    }
}

@Test
fun plaintextTokenAndPasswordNeverReachTheDatabaseFile() {
    withTestStore { s, dir ->
        val users = UserRepo(s)
        users.create("erin", hashPassword("s3cret-pass-phrase"))
        val issued = TokenService(users, TokenRepo(s)).login("erin", "s3cret-pass-phrase", "x")!!
        assertNotNull(TokenService(users, TokenRepo(s)).authenticate(issued.token))
        var bytes = readFile(dir + "/genki.db").decodeToString()
        try {
            bytes += readFile(dir + "/genki.db-wal").decodeToString() // WAL mode: recent rows may only be there
        } catch (e: Exception) {
            // no wal file
        }
        assertTrue(bytes.contains("erin"), "sanity: the scan reads the database")
        assertTrue(bytes.contains(sha256Hex(issued.token)))
        assertFalse(bytes.contains(issued.token), "plaintext token in the db")
        assertFalse(bytes.contains("s3cret-pass-phrase"), "plaintext password in the db")
    }
}

@Test
fun parseIdRejectsGarbage() {
    assertEquals(42L, parseId("42"))
    assertNull(parseId(""))
    assertNull(parseId("abc"))
    assertNull(parseId("1x"))
}

@Test
fun concurrentLoginsAllSucceedOrFailCorrectly() {
    withTestStore { s, _ ->
        val users = UserRepo(s)
        users.create("frank", hashPassword("pw"))
        val svc = TokenService(users, TokenRepo(s))
        val n = 12
        val results = Chan<Int>(n)
        for (i in 0 until n) {
            go {
                var code = 9
                try {
                    // even i: right password, odd i: wrong; every third: unknown user
                    val name = if (i % 3 == 2) "ghost" else "frank"
                    val pw = if (i % 2 == 0) "pw" else "bad"
                    val t = svc.login(name, pw, "c")
                    code = if (t != null) 1 else 0
                    if (i % 3 == 2 || i % 2 == 1) { if (t != null) code = 8 } else { if (t == null) code = 7 }
                } catch (e: Exception) {
                    code = 6
                }
                results.send(code)
            }
        }
        for (i in 0 until n) {
            val c = results.receive()
            assertTrue(c == 0 || c == 1, "unexpected login outcome " + c)
        }
    }
}
