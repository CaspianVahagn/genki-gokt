package genki.sentinel.api

import genki.sentinel.agents.AgentException
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.store.AgentBuildRepo
import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER
import go.context.background
import go.crypto.sha256
import go.encoding.hex
import go.os.FileMode
import go.os.exec.command
import go.os.mkdirTemp
import go.os.readFile
import go.os.removeAll
import go.os.writeFile
import kotlin.test.*

// The agent of the upload tests: a tiny Go program that answers --describe with a graph (spec 05, Graph from --describe).
private const val TEST_AGENT_SRC = """package main

import (
	"fmt"
	"os"
)

func main() {
	if len(os.Args) > 1 && os.Args[1] == "--describe" {
		fmt.Println("{\"stages\":[]}")
		return
	}
	fmt.Println("agent")
}
"""

// Builds the test agent in dir (go build, no module: the file has only standard imports) and returns the binary.
private fun buildTestAgent(dir: String): ByteArray {
    writeFile(dir + "/main.go", TEST_AGENT_SRC.toByteArray(), FileMode("644".toInt(8)))
    val cmd = command("go", "build", "-o", "agent", "main.go")
    cmd.dir = dir
    cmd.run()
    return readFile(dir + "/agent")
}

// Lowercase hex SHA-256 of the bytes: the X-Genki-Sha256 header.
private fun shaOf(data: ByteArray): String {
    val h = sha256.new()
    h.write(data)
    return hex.encodeToString(h.sum(null))
}

@Test
fun uploadedAgentIsDescribedStoredPinnedAndResolved() {
    val work = mkdirTemp("", "genki-agent-bin-")
    try {
        withApi { env ->
            val bin = buildTestAgent(work)
            val sha = shaOf(bin)
            val maint = env.userWithToken("maint", false)
            val repo = env.repos.create("hello", "https://example.com/hello.git", "main", "upload", false, 3600)
            env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
            val base = env.url + "/api/repos/" + repo.id.toString()

            val up = callRaw(base + "/agents", maint.second, sha, bin)
            assertEquals(201, up.status, up.body)
            assertTrue(up.body.contains("\"status\":\"Ready\""), up.body)
            assertTrue(up.body.contains("stages"), up.body)
            val id = idOf(up.body)

            val again = callRaw(base + "/agents", maint.second, sha, bin)
            assertEquals(200, again.status, again.body)
            assertEquals(id, idOf(again.body))

            val list = call("GET", base + "/agents", maint.second, null)
            assertEquals(200, list.status, list.body)
            assertTrue(list.body.contains("\"id\":" + id.toString()), list.body)

            val pin = call("PUT", base + "/pinned-agent", maint.second, "{\"agentId\":" + id.toString() + "}")
            assertEquals(200, pin.status, pin.body)
            assertTrue(pin.body.contains("\"pinnedAgentId\":" + id.toString()), pin.body)

            val reg = AgentRegistry(env.dir, AgentBuildRepo(env.store), env.repos)
            val resolved = reg.resolve(background(), env.repos.get(repo.id)!!, "/nonexistent")
            assertEquals(id, resolved.id)
            assertTrue(resolved.path.endsWith("/agents/" + repo.id.toString() + "/upload-" + sha + "/agent"), resolved.path)
            assertEquals(bin.size, readFile(resolved.path).size)

            val other = env.repos.create("other", "https://example.com/other.git", "main", "upload", false, 3600)
            var detail = ""
            try {
                reg.resolve(background(), other, "/nonexistent")
            } catch (e: AgentException) {
                detail = e.detail
            }
            assertTrue(detail.contains("no agent"), detail)
        }
    } finally {
        removeAll(work)
    }
}

@Test
fun uploadRejectsWrongDigestNonElfAndMissingHeader() {
    withApi { env ->
        val maint = env.userWithToken("maint", false)
        val repo = env.repos.create("hello", "https://example.com/hello.git", "main", "upload", false, 3600)
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/agents"

        val script = "#!/bin/sh\necho hi\n".toByteArray()
        val wrong = callRaw(base, maint.second, shaOf("other".toByteArray()), script)
        assertEquals(400, wrong.status, wrong.body)
        assertTrue(wrong.body.contains("\"code\":\"bad_request\""), wrong.body)

        val shell = callRaw(base, maint.second, shaOf(script), script)
        assertEquals(422, shell.status, shell.body)
        assertTrue(shell.body.contains("\"code\":\"invalid_agent\""), shell.body)

        val noHeader = callRaw(base, maint.second, null, script)
        assertEquals(400, noHeader.status, noHeader.body)

        val list = call("GET", env.url + "/api/repos/" + repo.id.toString() + "/agents", maint.second, null)
        assertEquals(200, list.status, list.body)
        assertEquals("[]", list.body.trim())
    }
}

@Test
fun agentUploadAndPinNeedMaintainerAndListNeedsViewer() {
    withApi { env ->
        val maint = env.userWithToken("maint", false)
        val viewer = env.userWithToken("viewer", false)
        val outsider = env.userWithToken("outsider", false)
        val repo = env.repos.create("hello", "https://example.com/hello.git", "main", "upload", false, 3600)
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val base = env.url + "/api/repos/" + repo.id.toString()
        val script = "#!/bin/sh\necho hi\n".toByteArray()

        assertEquals(403, callRaw(base + "/agents", viewer.second, shaOf(script), script).status)
        assertEquals(404, callRaw(base + "/agents", outsider.second, shaOf(script), script).status)
        assertEquals(403, call("PUT", base + "/pinned-agent", viewer.second, "{\"agentId\":1}").status)
        assertEquals(404, call("PUT", base + "/pinned-agent", outsider.second, "{\"agentId\":1}").status)
        assertEquals(200, call("GET", base + "/agents", viewer.second, null).status)
        assertEquals(404, call("GET", base + "/agents", outsider.second, null).status)
        assertEquals(200, call("GET", base + "/agents", maint.second, null).status)
    }
}

@Test
fun buildLogRouteServesTheLogOfABuiltAgentToViewersOnly() {
    withApi { env ->
        val viewer = env.userWithToken("viewer", false)
        val outsider = env.userWithToken("outsider", false)
        val repo = env.repos.create("hello", "https://example.com/hello.git", "main", "build", false, 3600)
        val other = env.repos.create("other", "https://example.com/other.git", "main", "build", false, 3600)
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val builds = AgentBuildRepo(env.store)
        val dir = env.dir + "/agents/" + repo.id.toString() + "/build-abc"
        go.os.mkdirAll(dir, FileMode("755".toInt(8)))
        writeFile(dir + "/build.log", "==> gokt build\nPipeline.kt:3:9: error: Type mismatch\n".toByteArray(), FileMode("644".toInt(8)))
        val row = builds.insertBuilding(repo.id, "abc", dir + "/agent")
        builds.markFailed(row.id, "Pipeline.kt:3:9: error: Type mismatch")
        val up = builds.insert(repo.id, "upload", "f".repeat(64), dir + "/agent", "Ready", "{}")
        val foreign = builds.insertBuilding(other.id, "zzz", dir + "/agent")
        val base = env.url + "/api/repos/" + repo.id.toString() + "/agents/"

        val ok = call("GET", base + row.id.toString() + "/log", viewer.second, null)
        assertEquals(200, ok.status, ok.body)
        assertTrue(ok.body.contains("\"status\":\"Failed\""), ok.body)
        assertTrue(ok.body.contains("\"error\":\"Pipeline.kt:3:9: error: Type mismatch\""), ok.body)
        assertTrue(ok.body.contains("gokt build\\nPipeline.kt:3:9: error: Type mismatch\\n"), ok.body)
        assertTrue(ok.body.contains("\"truncated\":false"), ok.body)

        // The list shows the failure reason and the tree hash
        val list = call("GET", env.url + "/api/repos/" + repo.id.toString() + "/agents", viewer.second, null)
        assertTrue(list.body.contains("\"treeSha256\":\"abc\"") && list.body.contains("\"error\":\"Pipeline.kt:3:9"), list.body)

        assertEquals(404, call("GET", base + up.id.toString() + "/log", viewer.second, null).status)
        assertEquals(404, call("GET", base + foreign.id.toString() + "/log", viewer.second, null).status)
        assertEquals(404, call("GET", base + "999/log", viewer.second, null).status)
        assertEquals(404, call("GET", base + row.id.toString() + "/log", outsider.second, null).status)
        assertEquals(401, call("GET", base + row.id.toString() + "/log", "", null).status)
    }
}

private class CollectSink : genki.sentinel.runs.EventSink {
    val seen = mutableListOf<String>()

    override fun publish(topic: String, type: String, payloadJson: String) {
        seen.add(topic + " " + type + " " + payloadJson)
    }

    override fun publishLog(topic: String, batch: genki.sentinel.runs.LogBatch) { }
}

@Test
fun buildEventsGoToTheBuildTopicAndTheRepoTopic() {
    withApi { env ->
        val repo = env.repos.create("hello", "https://example.com/hello.git", "main", "build", false, 3600)
        val builds = AgentBuildRepo(env.store)
        val row = builds.insertBuilding(repo.id, "abc", "/x/agent")
        val sink = CollectSink()
        val ev = HubBuildEvents(sink)
        ev.updated(row)
        ev.log(row.id, listOf("a", "b"))
        val id = row.id.toString()
        assertEquals(3, sink.seen.size)
        assertTrue(sink.seen[0].startsWith("agentbuild:" + id + " agentbuild.updated {"), sink.seen[0])
        assertTrue(sink.seen[0].contains("\"status\":\"Building\"") && sink.seen[0].contains("\"treeSha256\":\"abc\""), sink.seen[0])
        assertTrue(sink.seen[1].startsWith("repo:" + repo.id.toString() + " agentbuild.updated {"), sink.seen[1])
        assertEquals("agentbuild:" + id + " agentbuild.log {\"buildId\":" + id + ",\"lines\":[\"a\",\"b\"]}", sink.seen[2])
    }
}
