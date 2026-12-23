package genki.sentinel.store

import go.os.mkdirTemp
import go.os.removeAll
import kotlin.test.*

private val SPEC_TABLES = listOf(
    "agent_build", "api_token", "artifact", "audit_event", "data_entry", "input_request", "kek_version",
    "plugin_kv", "repo", "repo_member", "run", "schema_version", "secret", "secret_binding", "stage_run", "trigger", "user",
)

@Test
fun freshDbAppliesMigrationOnceAndReopenAppliesNothing() {
    val dir = mkdirTemp("", "genki-store-")
    try {
        val path = dir + "/genki.db"
        val first = openStore(path)
        assertEquals(6, first.migrationsApplied)
        assertEquals("6", first.queryString("SELECT MAX(version) FROM schema_version"))
        first.close()
        val second = openStore(path)
        assertEquals(0, second.migrationsApplied)
        assertEquals("6", second.queryString("SELECT COUNT(*) FROM schema_version"))
        second.close()
    } finally {
        removeAll(dir)
    }
}

@Test
fun pragmasAreApplied() = withTestStore { s, _ ->
    assertEquals("wal", s.queryString("PRAGMA journal_mode"))
    assertEquals("1", s.queryString("PRAGMA foreign_keys"))
    assertEquals("5000", s.queryString("PRAGMA busy_timeout"))
}

@Test
fun allSpecTablesExist() = withTestStore { s, _ ->
    assertEquals(SPEC_TABLES, s.tableNames())
}

@Test
fun foreignKeysAreEnforced() = withTestStore { s, _ ->
    val repo = RepoRepo(s).create("r", "https://example.com/r.git")
    assertFailsWith<Exception> {
        s.db.exec("INSERT INTO repo_member (repo_id, user_id, role) VALUES (?, ?, ?)", repo.id, 999, "viewer")
    }
    // the same insert with an existing user works, so the failure above was the FK
    val u = UserRepo(s).create("bob", "hash")
    s.db.exec("INSERT INTO repo_member (repo_id, user_id, role) VALUES (?, ?, ?)", repo.id, u.id, "viewer")
}

@Test
fun usernameIsCaseInsensitiveUnique() = withTestStore { s, _ ->
    val users = UserRepo(s)
    users.create("Alice", "h1")
    assertFailsWith<Exception> { users.create("alice", "h2") }
    assertFailsWith<Exception> { users.create("ALICE", "h3") }
    val found = users.byUsername("aLiCe")
    assertNotNull(found)
    assertEquals("Alice", found.username)
}

@Test
fun userRoundTrip() = withTestStore { s, _ ->
    val users = UserRepo(s)
    val created = users.create("root", "argon", true)
    assertEquals(created, users.byUsername("root"))
    assertNull(users.byUsername("nobody"))
}

@Test
fun repoCreateAndListWithNullableColumns() = withTestStore { s, _ ->
    val repos = RepoRepo(s)
    val b = repos.create("beta", "https://example.com/b.git", "develop")
    repos.create("alpha", "https://example.com/a.git")
    val all = repos.list()
    assertEquals(listOf("alpha", "beta"), all.map { it.name })
    assertEquals(b, all[1])
    assertEquals("develop", b.defaultBranch)
    assertEquals(".genki", b.pipelineDir)
    assertEquals("build", b.agentSource)
    assertNull(b.pinnedAgentId)
    assertNull(b.gitCredentialSecret)
    assertEquals(1L, b.nextRunNumber)
    assertFalse(b.allowConcurrent)
    assertFailsWith<Exception> { repos.create("alpha", "https://dup") }
}

@Test
fun runNumberUniquePerRepo() = withTestStore { s, _ ->
    val repos = RepoRepo(s)
    val a = repos.create("a", "u")
    val b = repos.create("b", "u")
    s.db.exec("INSERT INTO agent_build (repo_id, source, status, created_at) VALUES (?, 'build', 'ready', 0)", a.id)
    fun insertRun(repoId: Long, n: Long) =
        s.db.exec("INSERT INTO run (repo_id, number, status, queued_at) VALUES (?, ?, 'Queued', 0)", repoId, n)
    insertRun(a.id, 1)
    insertRun(b.id, 1)
    assertFailsWith<Exception> { insertRun(a.id, 1) }
}
