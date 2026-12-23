package genki.dsl.docker

import go.archive.tar.fileInfoHeader
import go.archive.tar.Writer as TarWriter
import go.archive.tar.newWriter
import go.github.com.moby.patternmatcher.*
import go.github.com.moby.patternmatcher.ignorefile.readAll
import go.io.PipeWriter
import go.io.copy
import go.io.fs.FileInfo
import go.io.fs.skipDir
import go.errors.new as errorsNew
import go.os.ModeSymlink
import go.os.open
import go.os.readlink
import go.strings.newReader
import go.path.filepath.join
import gokotlin.fs.readTextOrNull
import gokotlin.fs.walk

// The build context of dockerBuild (spec 02, Stage execution): the directory as a tar stream that the daemon reads while it is written, so
// the context is never held in memory. The .dockerignore of the directory is honoured (a `!` pattern re-includes); the Dockerfile and the
// .dockerignore are always sent. File modes and symlinks are kept; the names are slash paths relative to the directory.

// Writes the context of dir to pw and closes pw: with the error that stopped the writing, when there was one. Runs in a goroutine; the
// reader closing early (the build ended) makes the writes fail, which ends the walk.
fun streamBuildContext(pw: PipeWriter, dir: String, dockerfile: String) {
    try {
        writeBuildContext(pw, dir, dockerfile)
        pw.close()
    } catch (e: GoError) {
        pw.closeWithError(e)
    } catch (e: Exception) {
        pw.closeWithError(goError(e.message ?: "build context failed"))
    }
}

// The GoError with this text. Kotlin cannot make one: a Go error is made by the runtime, so errors.New is called and its error caught.
// GK-129: there is no Kotlin constructor of GoError, and the Go `errors.New` binding returns Unit and throws its error, so the error is caught.
private fun goError(message: String): GoError {
    try {
        errorsNew(message)
    } catch (e: GoError) {
        return e
    }
    throw IllegalStateException("errors.New returned no error")
}

// The tar of dir on w (the writer is closed by the caller). dockerfile is the cleaned path of the Dockerfile in dir.
private fun writeBuildContext(w: PipeWriter, dir: String, dockerfile: String) {
    val rules = ignoreRules(dir)
    val tw = newWriter(w)
    walk(dir) { path, entry ->
        // the directory itself is not an entry; the rest are relative slash paths
        if (path == dir) {
            null
        } else {
            val rel = path.substring(dir.length + 1)
            val isDir = entry.isDir()
            val keep = rel == dockerfile || rel == ".dockerignore"
            val r = rules
            if (r == null || keep || !r.matchesOrParentMatches(rel)) {
                addEntry(tw, path, rel, isDir, entry.info())
                null
            } else {
                // An ignored directory is walked only when a `!` pattern could re-include something in it, or when it holds the Dockerfile.
                // Nothing ignored is added: the Dockerfile and the .dockerignore are the only files sent from an ignored directory.
                if (isDir && !r.exclusions() && !dockerfile.startsWith(rel + "/")) skipDir else null
            }
        }
    }
    tw.close()
}

// One entry of the tar: its header from the file info (mode, symlink target), then the bytes of a regular file.
private fun addEntry(tw: TarWriter, path: String, rel: String, isDir: Boolean, info: FileInfo) {
    val target = if (info.mode().type() == ModeSymlink) readlink(path) else ""
    val header = fileInfoHeader(info, target)
    header.name = if (isDir) rel + "/" else rel
    tw.writeHeader(header)
    if (info.mode().isRegular()) {
        val f = open(path)
        try {
            copy(tw, f)
        } finally {
            f.close()
        }
    }
}

// The matcher of the directory's .dockerignore; null when there is none.
private fun ignoreRules(dir: String): PatternMatcher? {
    val text = readTextOrNull(join(dir, ".dockerignore")) ?: return null
    val patterns = readAll(newReader(text))
    return new(patterns)
}
