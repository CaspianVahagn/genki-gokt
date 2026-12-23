package genki.sentinel.agents

import go.os.FileMode
import go.os.chmod
import go.os.exec.command
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import go.os.symlink
import go.os.writeFile
import kotlin.test.*

// The tree hash of `.genki/` (decision D22, spec 05 Constraints): stable across file order, clones and build output, changed by an edit.

private fun put(dir: String, rel: String, text: String) {
    val to = dir + "/" + rel
    mkdirAll(to.substring(0, to.lastIndexOf("/")), FileMode("755".toInt(8)))
    writeFile(to, text.toByteArray(), FileMode("644".toInt(8)))
}

private fun fixture(dir: String, order: List<String>) {
    val files = mapOf(
        "gokt.yaml" to "program: agent\n",
        "src/main/kotlin/Pipeline.kt" to "fun main() {}\n",
        "src/main/kotlin/build/Util.kt" to "package build\n",
        "go.mod" to "module x\n",
    )
    for (name in order) put(dir, name, files[name]!!)
}

private fun withTemp(block: (String) -> Unit) {
    val dir = mkdirTemp("", "genki-tree-")
    try {
        block(dir)
    } finally {
        removeAll(dir)
    }
}

@Test
fun treeHashIsStableAcrossCreationOrderAndIgnoresBuildOutput() {
    withTemp { dir ->
        fixture(dir + "/a", listOf("gokt.yaml", "src/main/kotlin/Pipeline.kt", "src/main/kotlin/build/Util.kt", "go.mod"))
        fixture(dir + "/b", listOf("go.mod", "src/main/kotlin/build/Util.kt", "src/main/kotlin/Pipeline.kt", "gokt.yaml"))
        val h = treeHash(dir + "/a")
        assertEquals(64, h.length)
        assertEquals(h, treeHash(dir + "/b"))

        // The top-level output directories do not count ...
        for (skipped in listOf("gen/x.go", "out/agent", "build/gokt/last-build", ".gradle/v", ".kotlin/s")) put(dir + "/b", skipped, "junk")
        assertEquals(h, treeHash(dir + "/b"))
        // ... a directory of the same name deeper down is source (src/main/kotlin/build/Util.kt is in the fixture): editing it changes the hash.
        put(dir + "/b", "src/main/kotlin/build/Util.kt", "package build2\n")
        assertNotEquals(h, treeHash(dir + "/b"))
    }
}

@Test
fun treeHashChangesOnEditAddRenameAndExecBitButNotOnMtimeOrOtherModeBits() {
    withTemp { dir ->
        val d = dir + "/t"
        fixture(d, listOf("gokt.yaml", "src/main/kotlin/Pipeline.kt", "go.mod"))
        val h = treeHash(d)

        put(d, "src/main/kotlin/Pipeline.kt", "fun main() { println(1) }\n")
        val edited = treeHash(d)
        assertNotEquals(h, edited)
        put(d, "src/main/kotlin/Pipeline.kt", "fun main() {}\n")
        assertEquals(h, treeHash(d))

        put(d, "extra.txt", "x")
        assertNotEquals(h, treeHash(d))
        removeAll(d + "/extra.txt")
        assertEquals(h, treeHash(d))

        // The same content under another path is another tree.
        command("mv", d + "/go.mod", d + "/go.mod2").run()
        assertNotEquals(h, treeHash(d))
        command("mv", d + "/go.mod2", d + "/go.mod").run()

        // Other mode bits and the mtime are the checkout's business: not part of the hash. The executable bit is.
        chmod(d + "/go.mod", FileMode("664".toInt(8)))
        command("touch", "-d", "2001-01-01", d + "/go.mod").run()
        assertEquals(h, treeHash(d))
        chmod(d + "/go.mod", FileMode("755".toInt(8)))
        assertNotEquals(h, treeHash(d))
    }
}

@Test
fun treeHashOfTwoGitClonesOfOneCommitIsTheSame() {
    withTemp { dir ->
        val work = dir + "/work"
        fixture(work + "/.genki", listOf("gokt.yaml", "src/main/kotlin/Pipeline.kt", "go.mod"))
        for (args in listOf(listOf("init", "-q", "-b", "main"), listOf("add", "-A"), listOf("commit", "-q", "-m", "x"))) {
            val all = mutableListOf("-c", "user.name=t", "-c", "user.email=t@example.com")
            all.addAll(args)
            val c = command("git", *all.toTypedArray())
            c.dir = work
            c.run()
        }
        command("git", "clone", "-q", work, dir + "/c1").run()
        command("sh", "-c", "umask 077 && git clone -q '" + work + "' '" + dir + "/c2'").run()
        assertEquals(treeHash(dir + "/c1/.genki"), treeHash(dir + "/c2/.genki"))
        assertEquals(treeHash(work + "/.genki"), treeHash(dir + "/c1/.genki"))
    }
}

@Test
fun treeHashCoversSymlinkTargetsAndCopyTreeKeepsThemAndSkipsTopLevelNames() {
    withTemp { dir ->
        val d = dir + "/t"
        fixture(d, listOf("gokt.yaml", "go.mod"))
        symlink("go.mod", d + "/link")
        val h = treeHash(d)
        removeAll(d + "/link")
        symlink("gokt.yaml", d + "/link")
        assertNotEquals(h, treeHash(d))

        put(d, ".git/config", "secret")
        put(d, "keep/.git/x", "nested .git is not top level")
        copyTree(d, dir + "/copy", setOf(".git"))
        assertTrue(isDirectory(dir + "/copy/keep/.git"))
        assertFalse(isDirectory(dir + "/copy/.git"))
        removeAll(d + "/.git")
        assertEquals(treeHash(d), treeHash(dir + "/copy"))
    }
}
