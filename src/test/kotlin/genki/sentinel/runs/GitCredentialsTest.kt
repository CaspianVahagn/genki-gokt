package genki.sentinel.runs

import genki.host.ChildLauncher
import genki.sentinel.store.*
import genki.testkit.*
import go.context.background
import go.os.readFile
import go.os.stat
import kotlin.test.*

// The git credential of a repo (spec 06), against the real git CLI and `git http-backend` behind Basic auth on a loopback port.

private const val TOKEN = PRIVATE_GIT_TOKEN

private fun withCredential(env: RunEnv, repo: Repo, name: String): Repo {
    env.repos.update(repo.copy(gitCredentialSecret = name))
    return env.repos.get(repo.id)!!
}

private fun missing(path: String): Boolean = try {
    stat(path)
    false
} catch (e: Exception) {
    true
}

private fun dirOf(auth: GitAuth): String =
    auth.env.first { it.startsWith("GIT_ASKPASS=") }.substring(12).replace("/askpass", "")

@Test
fun privateRepoIsCheckedOutWithTheCredential() = withRunEnv { env ->
    val file = makeGitRepo(env.dir + "/src")
    withPrivateGit(env.dir + "/src", DEFAULT_GIT_USER) { base ->
        val plain = env.repoWithAgent("private", base + "/bare.git")
        // no credential: the checkout fails
        val r1 = env.queue(plain)
        env.supervisor(ChildLauncher("plain")).run(background(), r1.id)
        env.writer.sync()
        assertEquals(RUN_ERRORED, env.status(r1.id))
        assertTrue(env.runs.get(r1.id)!!.error.startsWith("checkout: "), env.runs.get(r1.id)!!.error)

        // a name without a secret: the reason names it
        val repo = withCredential(env, plain, "GIT_TOKEN")
        val r2 = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), r2.id)
        env.writer.sync()
        assertEquals("checkout: git credential: no secret named GIT_TOKEN", env.runs.get(r2.id)!!.error)

        // the secret exists, unbound: the Sentinel may use it
        env.vault.put("GIT_TOKEN", null, TOKEN)
        val r3 = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), r3.id)
        env.writer.sync()
        assertEquals(RUN_SUCCEEDED, env.status(r3.id), env.runs.get(r3.id)!!.error)
        assertEquals(headSha(file), env.runs.get(r3.id)!!.commitSha)
        val rows = env.audit.list(10L, null).filter { it.action == "git.credential" }
        assertEquals(listOf("granted", "error"), rows.map { it.outcome })
        assertEquals("run:" + r3.id.toString(), rows[0].actor)

        // a wrong token: refused, and the error does not show it
        env.vault.put("GIT_TOKEN", null, "wrong-token-55")
        val r4 = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), r4.id)
        env.writer.sync()
        assertEquals(RUN_ERRORED, env.status(r4.id))
        assertFalse(env.runs.get(r4.id)!!.error.contains("wrong-token-55"), env.runs.get(r4.id)!!.error)
    }
}

@Test
fun credentialStaysOutOfTheCheckoutAndTheTempDirIsRemoved() = withRunEnv { env ->
    val file = makeGitRepo(env.dir + "/src")
    withPrivateGit(env.dir + "/src", "dana") { base ->
        val url = base + "/bare.git"
        val auth = gitAuthFor(url, "dana:" + TOKEN)
        val dir = dirOf(auth)
        // a pinned commit (fetch) and a branch (clone)
        assertEquals(headSha(file), gitCheckout(background(), url, "main", "", env.dir + "/a", auth.env))
        assertEquals(headSha(file), gitCheckout(background(), url, "main", headSha(file), env.dir + "/b", auth.env))
        assertEquals(mapOf("main" to headSha(file)), gitLsRemote(background(), url, auth.env))
        for (d in listOf("a", "b")) assertFalse(readFile(env.dir + "/" + d + "/.git/config").decodeToString().contains(TOKEN))
        assertFalse(readFile(dir + "/askpass").decodeToString().contains(TOKEN))
        auth.close()
        assertTrue(missing(dir))
    }
}

@Test
fun credentialIsNotSentToAnotherHost() = withRunEnv { env ->
    makeGitRepo(env.dir + "/src")
    withPrivateGit(env.dir + "/src", DEFAULT_GIT_USER) { base ->
        val auth = gitAuthFor("https://git.example.com/x.git", TOKEN)
        try {
            assertFailsWith<GitException> { gitLsRemote(background(), base + "/bare.git", auth.env) }
        } finally {
            auth.close()
        }
    }
}

@Test
fun pollUsesTheCredentialWithoutAnAuditRow() = withRunEnv { env ->
    val file = makeGitRepo(env.dir + "/src")
    withPrivateGit(env.dir + "/src", DEFAULT_GIT_USER) { base ->
        val repo = withCredential(env, env.repoWithAgent("polled", base + "/bare.git"), "GIT_TOKEN")
        val triggers = TriggerRepo(env.store)
        val scheduler = Scheduler(1, { _ -> false }, { _, _ -> })
        val runs = RunService(env.dir, env.repos, env.runs, env.stages, env.writer, scheduler, env.supervisor(FailingLauncher()), env.builds, env.inputs, env.broker)
        val service = TriggerService(triggers, env.repos, runs, credentials = GitCredentials(env.secrets, env.vault, env.audit))
        val tr = triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 0L)
        service.pollOnce(tr.id)
        assertEquals("git credential: no secret named GIT_TOKEN", triggers.get(tr.id)!!.lastError)
        env.vault.put("GIT_TOKEN", repo.id, TOKEN)
        service.pollOnce(tr.id)
        assertEquals("", triggers.get(tr.id)!!.lastError)
        assertEquals(mapOf("main" to headSha(file)), parseSeen(triggers.get(tr.id)!!.lastSeenSha))
        assertEquals(listOf("error"), env.audit.list(10L, null).filter { it.action == "git.credential" }.map { it.outcome })
    }
}

@Test
fun credentialMustFitTheUrl() {
    val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----"
    assertTrue(isSshUrl("git@example.com:team/x.git"))
    assertTrue(isSshUrl("ssh://git@example.com/x.git"))
    assertFalse(isSshUrl("https://example.com/x.git"))
    assertFalse(isSshUrl("/srv/a:b.git"))
    assertFailsWith<GitException> { gitAuthFor("http://git.example.com/x.git", TOKEN) }
    assertFailsWith<GitException> { gitAuthFor("file:///srv/x.git", TOKEN) }
    assertFailsWith<GitException> { gitAuthFor("https://example.com/x.git", key) }
    assertFailsWith<GitException> { gitAuthFor("git@example.com:x.git", TOKEN) }
    val auth = gitAuthFor("git@example.com:x.git", key)
    try {
        val cmd = auth.env.first { it.startsWith("GIT_SSH_COMMAND=") }
        val path = cmd.substring(cmd.indexOf("'") + 1, cmd.lastIndexOf("'"))
        assertEquals(key + "\n", readFile(path).decodeToString())
        assertEquals("600".toInt(8), stat(path).mode().perm().toInt())
    } finally {
        auth.close()
    }
}
