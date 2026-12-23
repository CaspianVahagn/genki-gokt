package genki.dsl

import gokotlin.fs.appendText as fsAppendText
import gokotlin.fs.exists as fsExists
import gokotlin.fs.readText as fsReadText
import gokotlin.fs.writeText as fsWriteText
import go.io.fs.glob as fsGlob
import go.os.dirFS
import go.path.filepath.isLocal
import go.path.filepath.join

// The files of the workspace for a stage body (spec 02, DSL surface, "Files and log lines"). Paths are relative to the workspace root; an
// absolute path, or one that leaves the workspace with `..`, is a PipelineException (checked lexically, before any file is touched).
class Workspace(private val root: String) {
    // The host path of a path relative to the workspace.
    fun path(p: String): String {
        if (!isLocal(p)) throw PipelineException("path outside the workspace: " + p)
        return join(root, p)
    }

    fun readText(p: String): String = fsReadText(path(p))

    // Creates or truncates the file; its directory must exist.
    fun writeText(p: String, text: String) {
        fsWriteText(path(p), text)
    }

    // Appends to the file, creating it when it is missing.
    fun appendText(p: String, text: String) {
        fsAppendText(path(p), text)
    }

    fun exists(p: String): Boolean = fsExists(path(p))

    // The files and directories matching the pattern (Go's path syntax, `tests/*/go.mod`), relative to the workspace, sorted. Only the pattern
    // is a pattern: the root is a directory (os.DirFS), so [, * or ? in its path are plain characters. No match: an empty list. A pattern that
    // leaves the workspace or is malformed is a PipelineException.
    fun glob(pattern: String): List<String> {
        if (!isLocal(pattern)) throw PipelineException("path outside the workspace: " + pattern)
        val matches = try {
            fsGlob(dirFS(root), pattern)
        } catch (e: GoError) {
            throw PipelineException("bad pattern " + pattern + ": " + e.message)
        }
        return matches.sorted()
    }
}
