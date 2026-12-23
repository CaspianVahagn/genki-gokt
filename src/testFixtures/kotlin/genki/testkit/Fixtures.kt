package genki.testkit

import gokotlin.exec.command
import gokotlin.exec.outputText
import gokotlin.fs.mkdirAll
import gokotlin.fs.writeText

// Shared by the tests of every package: src/testFixtures/kotlin, which only `gokt test` compiles (ADR-0052). Before v0.8.0-alpha each
// package kept its own copy (GK-029).


// git with a fixed identity, run in dir. Throws when git fails.
fun gitIn(dir: String, vararg args: String) {
    command("git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args) { this.dir = dir }.run()
}

// A bare repo with one commit on main, made from files (name -> content). Returns its file:// URL. under is a scratch dir.
fun makeGitRepo(under: String, files: Map<String, String> = mapOf("a" to "x")): String {
    val work = under + "/work"
    mkdirAll(work)
    gitIn(work, "init", "-q", "-b", "main")
    for ((name, content) in files) {
        val slash = name.lastIndexOf("/")
        if (slash > 0) mkdirAll(work + "/" + name.substring(0, slash))
        writeText(work + "/" + name, content)
    }
    gitIn(work, "add", "-A")
    gitIn(work, "commit", "-q", "-m", "init")
    val bare = under + "/bare.git"
    gitIn(under, "clone", "-q", "--bare", work, bare)
    return "file://" + bare
}

// The commit sha of main in the bare repo at the file:// url.
fun headSha(url: String): String = command("git", "--git-dir=" + url.substring(7), "rev-parse", "main") {}.outputText().trim()
