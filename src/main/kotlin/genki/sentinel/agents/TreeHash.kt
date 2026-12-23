package genki.sentinel.agents

import go.crypto.sha256
import go.encoding.hex
import go.io.fs.skipDir
import go.os.FileMode
import go.os.mkdirAll
import go.os.readFile
import go.os.readlink
import go.os.symlink
import go.os.writeFile
import go.path.filepath.rel
import go.path.filepath.toSlash
import gokotlin.fs.walk

// The tree hash of a repo's `.genki/` (decision D22, spec 05 Constraints) and the file copies the builder works on.

// One file below a walked root: rel is the path from the root with "/" separators, link is the target of a symlink ("" for a regular file),
// exec is the owner executable bit (the only mode bit that counts, so umask and checkout differences do not change the hash).
class TreeEntry(val rel: String, val abs: String, val link: String, val exec: Boolean)

// The top-level names of `.genki/` that are build output, not source.
val TREE_HASH_SKIP: Set<String> = setOf("gen", "out", "build", ".gradle", ".kotlin")

// Every regular file and symlink below root, sorted by rel (byte order). Names in skipTop are skipped at the top level only (a package
// directory called `build` deeper down is source). Directories that hold no file leave no trace. Other file kinds are ignored.
fun walkTree(root: String, skipTop: Set<String>): List<TreeEntry> {
    val out = mutableListOf<TreeEntry>()
    walk(root) { path, e ->
        val childRel = toSlash(rel(root, path))
        val top = !childRel.contains("/")
        if (childRel == ".") null
        else if (top && skipTop.contains(childRel)) (if (e.isDir()) skipDir else null)
        else if (e.isDir()) null
        else {
            val mode = e.info().mode()
            if (mode.isRegular()) out.add(TreeEntry(childRel, path, "", (mode.perm().toInt() and 64) != 0))
            else readlinkOrNull(path)?.let { out.add(TreeEntry(childRel, path, it, false)) }
            null
        }
    }
    // byte order of the whole path, not the walk's per-directory order ("a-b" sorts before "a/b")
    return out.sortedBy { it.rel }
}

// The target of a symlink; null for any other kind of file (a socket, a device).
private fun readlinkOrNull(path: String): String? = try {
    readlink(path)
} catch (e: Exception) {
    null
}

// sha256 (lowercase hex) over the sorted (path, executable bit, content) of dir, without the top-level build output (TREE_HASH_SKIP).
// Each entry is length-framed, so no two different trees give the same byte stream. dir must exist.
fun treeHash(dir: String): String {
    val h = sha256.new()
    for (e in walkTree(dir, TREE_HASH_SKIP)) {
        val body = if (e.link != "") e.link.toByteArray() else readFile(e.abs)
        val kind = if (e.link != "") "L" else if (e.exec) "X" else "F"
        h.write((kind + " " + e.rel.length.toString() + " " + e.rel + " " + body.size.toString() + "\n").toByteArray())
        h.write(body)
        h.write("\n".toByteArray())
    }
    return hex.encodeToString(h.sum(null))
}

// Copies the files below src into dst (created, mode 0700 for the directories, 0755/0644 for the files): the same walk as the hash, with skipTop
// left out. Owner and timestamps are the copier's, so a copy is writable for whoever runs the Sentinel.
fun copyTree(src: String, dst: String, skipTop: Set<String>) {
    mkdirAll(dst, FileMode("700".toInt(8)))
    for (e in walkTree(src, skipTop)) {
        val to = dst + "/" + e.rel
        val slash = to.lastIndexOf("/")
        mkdirAll(to.substring(0, slash), FileMode("700".toInt(8)))
        if (e.link != "") {
            symlink(e.link, to)
        } else {
            writeFile(to, readFile(e.abs), FileMode((if (e.exec) "755" else "644").toInt(8)))
        }
    }
}

// What the builder leaves out of the library checkout it mounts: build output, VCS, the program project and the non-source directories.
val LIBRARY_COPY_SKIP: Set<String> = setOf(
    "gen", "build", ".gradle", ".kotlin", ".git", ".idea", ".run", ".claude", "app", "docs", "tickets", "examples", "go.work", "go.work.sum",
)
