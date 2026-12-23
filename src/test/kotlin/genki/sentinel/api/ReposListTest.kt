package genki.sentinel.api

import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER
import genki.sentinel.store.RunRepo
import go.encoding.json.unmarshal
import kotlin.test.*

// GET /api/repos (P7-01): every item carries the caller's role and the newest run of the repo, from two queries for the whole page
// (RepoRepo.page + RunRepo.latestPerRepo + MemberRepo.rolesOf), not one per repo. Spec: docs/spec/08-api-realtime.md.



private fun listRepos(env: ApiEnv, token: String): List<RepoDto> {
    var out: List<RepoDto> = listOf()
    val r = call("GET", env.url + "/api/repos", token, null)
    assertEquals(200, r.status, r.body)
    unmarshal(r.body.toByteArray(), ptr(out))
    return out
}

@Test
fun theRepoListCarriesTheCallersRoleAndTheLatestRun() {
    withApi { env ->
        val admin = env.userWithToken("root", true)
        val maint = env.userWithToken("maint", false)
        val viewer = env.userWithToken("view", false)
        val a = env.repos.create("a", "https://example.com/a.git")
        val b = env.repos.create("b", "https://example.com/b.git")
        val c = env.repos.create("c", "https://example.com/c.git")
        env.members.set(a.id, maint.first, ROLE_MAINTAINER)
        env.members.set(b.id, maint.first, ROLE_VIEWER)
        env.members.set(a.id, viewer.first, ROLE_VIEWER)
        val runs = RunRepo(env.store)
        runs.create(a.id, "main", "{}", null, null, "")
        val newest = runs.create(a.id, "main", "{}", null, null, "")
        runs.transition(newest.id, listOf("Queued"), "Succeeded", "", 1L, 2L)
        runs.create(b.id, "dev", "{}", null, null, "")

        val asAdmin = listRepos(env, admin.second)
        assertEquals(listOf("c", "b", "a"), asAdmin.map { it.name })
        assertEquals(listOf("admin", "admin", "admin"), asAdmin.map { it.role })
        // newest first: c has no run, b has #1 Queued, a has #2 Succeeded (not #1)
        assertNull(asAdmin[0].latestRun)
        assertEquals(1L, asAdmin[1].latestRun!!.number)
        assertEquals("Queued", asAdmin[1].latestRun!!.status)
        assertEquals(2L, asAdmin[2].latestRun!!.number)
        assertEquals("Succeeded", asAdmin[2].latestRun!!.status)
        assertEquals(newest.id, asAdmin[2].latestRun!!.id)

        val asMaint = listRepos(env, maint.second)
        assertEquals(listOf("b", "a"), asMaint.map { it.name })
        assertEquals(listOf("viewer", "maintainer"), asMaint.map { it.role })
        assertEquals(2L, asMaint[1].latestRun!!.number)

        val asViewer = listRepos(env, viewer.second)
        assertEquals(listOf("a"), asViewer.map { it.name })
        assertEquals("viewer", asViewer[0].role)

        // the single repo carries the role too
        val one = RepoDto()
        unmarshal(call("GET", env.url + "/api/repos/" + a.id.toString(), viewer.second, null).body.toByteArray(), one)
        assertEquals("viewer", one.role)
        assertEquals(c.id, asAdmin[0].id)
    }
}

@Test
fun latestPerRepoIsOneQueryForManyRepos() {
    withApi { env ->
        val runs = RunRepo(env.store)
        val ids = mutableListOf<Long>()
        for (i in 1..30) {
            val r = env.repos.create("r$i", "https://example.com/r.git")
            ids.add(r.id)
            for (n in 1..(i % 4)) runs.create(r.id, "main", "{}", null, null, "")
        }
        val got = runs.latestPerRepo(ids)
        for (i in 1..30) {
            val id = ids[i - 1]
            if (i % 4 == 0) {
                assertNull(got[id], "repo $i")
            } else {
                assertEquals((i % 4).toLong(), got[id]!!.number, "repo $i")
            }
        }
        assertEquals(0, runs.latestPerRepo(listOf()).size)
    }
}
