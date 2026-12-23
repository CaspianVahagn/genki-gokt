package genki.cli

import genki.protocol.Log
import genki.protocol.RunEnd
import genki.protocol.Message
import genki.sentinel.api.AgentDto
import genki.sentinel.api.PinRequest
import genki.sentinel.api.RepoDto
import go.crypto.sha256
import go.encoding.hex
import go.encoding.json.marshal
import go.os.readFile
import gokotlin.json.decodeJson

// `genki agent upload <repo> <file> [--pin]` (P3-03): uploads an agent binary to a Sentinel with the credentials of `genki login`.
// Spec: docs/spec/05-agent-builds.md (Upload), docs/spec/08-api-realtime.md (Agents). Exit codes: 0 done, 1 failed, 2 usage.

const val AGENT_USAGE = """usage: genki agent upload <repo> <file> [--pin]
       genki agent builds <repo>
       genki agent log <repo> <id>
       genki agent build <repo> [--ref r]"""

// `genki agent <args>`. Returns the exit code.
fun agentCommand(args: List<String>): Int {
    if (args.isEmpty() || (args[0] != "upload" && args[0] != "builds" && args[0] != "log" && args[0] != "build")) {
        println(AGENT_USAGE)
        return 2
    }
    if (args[0] == "build") return agentBuildNowCommand(args.drop(1))
    if (args[0] == "builds" || args[0] == "log") return agentBuildsCommand(args[0], args.drop(1))
    var repoName = ""
    var file = ""
    var pin = false
    for (a in args.drop(1)) {
        if (a == "--pin") {
            pin = true
        } else if (a.startsWith("--")) {
            println("genki agent upload: unknown flag " + a)
            return 2
        } else if (repoName == "") {
            repoName = a
        } else if (file == "") {
            file = a
        } else {
            println("genki agent upload: unexpected argument " + a)
            return 2
        }
    }
    if (repoName == "" || file == "") {
        println(AGENT_USAGE)
        return 2
    }
    return agentUpload(repoName, file, pin)
}

// Reads the saved credentials (written by `genki login`). Null after printing why not.
fun savedCredentials(): Credentials? {
    val c = cliCredentials()
    if (c == null) println("genki agent upload: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
    return c
}

// Lowercase hex SHA-256 of the file's bytes: the X-Genki-Sha256 header.
fun sha256OfBytes(data: ByteArray): String {
    val h = sha256.new()
    h.write(data)
    return hex.encodeToString(h.sum(null))
}

// Uploads the file to the repo named repoName; with pin, makes the new agent the repo's pinned agent.
fun agentUpload(repoName: String, file: String, pin: Boolean): Int {
    val creds = savedCredentials() ?: return 1
    val data = try {
        readFile(file)
    } catch (e: Exception) {
        println("genki agent upload: cannot read " + file + ": " + e.message)
        return 1
    }
    val repoId = findRepoId(creds, repoName) ?: return 1
    val sha = sha256OfBytes(data)
    val up = apiRequest("POST", creds.url + "/api/repos/" + repoId.toString() + "/agents", creds.token, "application/octet-stream", sha, data)
    if (up.status != 201 && up.status != 200) {
        println("genki agent upload: " + errorMessage(up))
        return 1
    }
    val agent = AgentDto()
    up.body.decodeJson(agent)
    val note = if (up.status == 200) " (already uploaded)" else ""
    println("uploaded agent " + agent.id.toString() + " to " + repoName + note + ", sha256 " + sha)
    if (pin) {
        val put = apiRequest(
            "PUT", creds.url + "/api/repos/" + repoId.toString() + "/pinned-agent", creds.token, "application/json", "",
            marshal(PinRequest(agent.id)),
        )
        if (put.status != 200) {
            println("genki agent upload: pin failed: " + errorMessage(put))
            return 1
        }
        println("pinned agent " + agent.id.toString() + " on " + repoName)
    }
    return 0
}

// The id of the repo with this name among the repos the user may see (first page of 200), or null after printing why.
fun findRepoId(creds: Credentials, repoName: String): Long? {
    val list = apiRequest("GET", creds.url + "/api/repos?limit=200", creds.token, "", "", null)
    if (list.status != 200) {
        println("genki agent upload: " + errorMessage(list))
        return null
    }
    val repos = list.body.decodeJson<List<RepoDto>>()
    for (r in repos) {
        if (r.name == repoName) return r.id
    }
    println("genki agent upload: no repo named " + repoName)
    return null
}

// `genki agent builds <repo>` and `genki agent log <repo> <id>` (P5-03): the agent builds of a repo and the log of one (viewer).
fun agentBuildsCommand(sub: String, args: List<String>): Int {
    val want = if (sub == "builds") 1 else 2
    if (args.size != want || args[0].startsWith("--") || (want == 2 && args[1].startsWith("--"))) {
        println(AGENT_USAGE)
        return 2
    }
    var id = 0L
    if (sub == "log") {
        try {
            id = args[1].toLong()
        } catch (e: Exception) {
            println("genki agent log: the build id is a number, got " + args[1])
            return 2
        }
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki agent " + sub + ": not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val repoId = repoIdOf(api, args[0])
        if (sub == "builds") {
            val rows = api.builds(repoId)
            for (b in rows) {
                println("#" + b.id.toString() + "  " + b.status + "  " + b.source + "  tree " + shortSha(b.treeSha256) + (if (b.error == "") "" else "  " + b.error))
            }
            if (rows.isEmpty()) println("(no agents)")
        } else {
            val l = api.buildLog(repoId, id)
            if (l.truncated) println("(the start of the log was cut)")
            print(l.log)
            if (l.log != "" && !l.log.endsWith("\n")) println("")
            println("-- build #" + l.agentId.toString() + ": " + l.status + (if (l.error == "") "" else ", " + l.error))
        }
    } catch (e: CmdUsage) {
        println("genki agent " + sub + ": " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki agent " + sub + ": " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}

// `genki agent build <repo> [--ref r]` (P9-02, maintainer): builds the repo's agent now. A Ready build (200) prints its id and exits 0. Otherwise
// the build's live log is followed (agentbuild:<id>) until its end, then the whole log is loaded and the lines not printed yet are printed.
// Exit 0 only when the status over REST is Ready (the live feed may give up while the build goes on).
fun agentBuildNowCommand(args: List<String>): Int {
    var repoName = ""
    var ref = ""
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--ref") {
            if (i >= args.size) {
                println("genki agent build: missing value for --ref")
                println(AGENT_USAGE)
                return 2
            }
            ref = args[i]
            i += 1
        } else if (a.startsWith("--ref=")) {
            ref = a.substring(6)
        } else if (a.startsWith("--")) {
            println("genki agent build: unknown flag " + a)
            println(AGENT_USAGE)
            return 2
        } else if (repoName == "") {
            repoName = a
        } else {
            println("genki agent build: unexpected argument " + a)
            println(AGENT_USAGE)
            return 2
        }
    }
    if (repoName == "") {
        println(AGENT_USAGE)
        return 2
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki agent build: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val repoId = repoIdOf(api, repoName)
        val b = api.buildAgent(repoId, ref)
        if (b.status == "Ready") {
            println("agent build #" + b.id.toString() + " of " + repoName + " is ready")
            return 0
        }
        println("agent build #" + b.id.toString() + " of " + repoName + " is " + b.status + ", following the log")
        val feed = api.openBuildFeed(b.id)
        return followBuild(api, repoId, b.id, feed, { line -> println(line) })
    } catch (e: CmdUsage) {
        println("genki agent build: " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki agent build: " + (e.message ?: "request failed"))
        return 1
    }
}

// Prints the live lines of a build until its RunEnd, then the lines of the whole log that the feed did not deliver (the feed starts after the
// build, and may drop lines when it gives up). Lines after the last one printed from the feed; the whole log when none came. Returns the exit code.
fun followBuild(api: HttpApi, repoId: Long, buildId: Long, feed: RunFeed, out: (String) -> Unit): Int {
    var lastLine = ""
    var haveLine = false
    var ended = false
    while (!ended) {
        val m = feed.events.receive()
        if (m is Log) {
            if (m.stage == "build") {
                out(m.line)
                lastLine = m.line
                haveLine = true
            } else if (m.stage == "status") {
                out("status " + m.stream + (if (m.line == "") "" else ": " + m.line))
            } else {
                out(m.line)
            }
        } else if (m is RunEnd) {
            ended = true
        }
    }
    feed.stop()
    val l = api.buildLog(repoId, buildId)
    var lines = l.log.split("\n")
    if (lines.isNotEmpty() && lines[lines.size - 1] == "") lines = lines.dropLast(1)
    var from = 0
    if (haveLine) {
        for (j in lines.indices) {
            if (lines[j] == lastLine) from = j + 1
        }
    }
    for (x in lines.drop(from)) out(x)
    if (l.status == "Ready") {
        out("build #" + buildId.toString() + " Ready")
        return 0
    }
    out("build #" + buildId.toString() + " " + l.status + (if (l.error == "") "" else ", " + l.error))
    return 1
}
