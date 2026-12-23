package genki.sentinel.api

import genki.sentinel.auth.hashPassword
import go.os.readFile
import kotlin.test.*

@Test
fun setupRequiredUntilTheFirstUserExists() {
    withApi { env ->
        assertEquals(200, call("GET", env.url + "/api/health", null, null).status)
        for (path in listOf("/api/me", "/api/repos", "/api/users", "/api/x")) {
            val r = call("GET", env.url + path, "gk_whatever", null)
            assertEquals(503, r.status, path)
            assertTrue(r.body.contains("\"code\":\"setup_required\""), r.body)
        }
        val login = call("POST", env.url + "/api/auth/token", null, "{\"username\":\"a\",\"password\":\"b\"}")
        assertEquals(503, login.status)
        env.users.create("root", hashPassword("pw"), true)
        assertEquals(401, call("GET", env.url + "/api/me", "gk_whatever", null).status)
    }
}

@Test
fun loginIssuesATokenThatOpensMe() {
    withApi { env ->
        env.users.create("alice", hashPassword("pw-alice"), true)
        val r = call("POST", env.url + "/api/auth/token", null, "{\"username\":\"alice\",\"password\":\"pw-alice\",\"label\":\"t\"}")
        assertEquals(201, r.status, r.body)
        assertTrue(r.body.contains("\"user\":\"alice\""), r.body)
        assertTrue(r.body.contains("\"isAdmin\":true"), r.body)
        val start = r.body.indexOf("\"token\":\"") + 9
        val token = r.body.substring(start, r.body.indexOf("\"", start))
        assertTrue(token.startsWith("gk_"))
        val me = call("GET", env.url + "/api/me", token, null)
        assertEquals(200, me.status)
        assertTrue(me.body.contains("\"user\":\"alice\""), me.body)
        assertEquals(401, call("GET", env.url + "/api/me", null, null).status)
        // the token reaches neither the db file nor its WAL in plaintext
        var bytes = readFile(env.dir + "/genki.db").decodeToString()
        try {
            bytes += readFile(env.dir + "/genki.db-wal").decodeToString()
        } catch (e: Exception) {
            // no wal
        }
        assertFalse(bytes.contains(token))
    }
}

@Test
fun wrongPasswordUnknownUserAndDisabledUserAnswerIdentically() {
    withApi { env ->
        env.users.create("alice", hashPassword("pw-alice"), true)
        val bob = env.users.create("bob", hashPassword("pw-bob"))
        env.users.setDisabled(bob.id, true)
        val wrong = call("POST", env.url + "/api/auth/token", null, "{\"username\":\"alice\",\"password\":\"nope\"}")
        val unknown = call("POST", env.url + "/api/auth/token", null, "{\"username\":\"ghost\",\"password\":\"nope\"}")
        val disabled = call("POST", env.url + "/api/auth/token", null, "{\"username\":\"bob\",\"password\":\"pw-bob\"}")
        assertEquals(401, wrong.status)
        assertEquals(401, unknown.status)
        assertEquals(401, disabled.status)
        assertEquals(wrong.body, unknown.body)
        assertEquals(wrong.body, disabled.body)
        assertEquals(400, call("POST", env.url + "/api/auth/token", null, "not json").status)
    }
}

@Test
fun patchedPasswordAndDisabledFlagTakeEffect() {
    withApi { env ->
        val admin = env.userWithToken("root", true)
        val u = env.users.create("zed", hashPassword("old-pw"))
        val body = "{\"username\":\"zed\",\"password\":\"%s\"}"
        assertEquals(201, call("POST", env.url + "/api/auth/token", null, body.replace("%s", "old-pw")).status)
        val patched = call("PATCH", env.url + "/api/users/" + u.id, admin.second, "{\"password\":\"new-pw\"}")
        assertEquals(200, patched.status, patched.body)
        assertFalse(patched.body.contains("argon2"), "no hash in the answer")
        assertEquals(401, call("POST", env.url + "/api/auth/token", null, body.replace("%s", "old-pw")).status)
        assertEquals(201, call("POST", env.url + "/api/auth/token", null, body.replace("%s", "new-pw")).status)
        call("PATCH", env.url + "/api/users/" + u.id, admin.second, "{\"disabled\":true}")
        assertEquals(401, call("POST", env.url + "/api/auth/token", null, body.replace("%s", "new-pw")).status)
        val list = call("GET", env.url + "/api/users", admin.second, null)
        assertTrue(list.body.contains("\"username\":\"zed\""), list.body)
        assertFalse(list.body.contains("argon2"), list.body)
        assertFalse(list.body.contains("password"), list.body)
    }
}
