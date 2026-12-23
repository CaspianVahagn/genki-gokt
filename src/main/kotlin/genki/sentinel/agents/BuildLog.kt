package genki.sentinel.agents

import genki.sentinel.store.AgentBuild
import go.os.File
import go.os.FileMode
import go.os.O_APPEND
import go.os.O_CREATE
import go.os.O_WRONLY
import go.os.openFile
import go.sync.Mutex
import gokotlin.concurrent.*

// What the agent builder publishes (spec 08: agentbuild.updated, agentbuild.log). genki.sentinel.runs depends on this package, so the Hub
// is reached through this interface (the api package implements it).
interface BuildEvents {
    // The build row changed (status, error, graph): publish it on agentbuild:<id> and repo:<repoId>.
    fun updated(build: AgentBuild)

    // New output lines of the build, in order.
    fun log(buildId: Long, lines: List<String>)
}

// For tests and a Sentinel without a hub.
class NoBuildEvents : BuildEvents {
    override fun updated(build: AgentBuild) { }

    override fun log(buildId: Long, lines: List<String>) { }
}

const val BUILD_LOG_FLUSH_MS = 100
const val BUILD_LOG_BATCH_LINES = 200

// The log of one build: every line goes to build.log at once and is queued for the hub; the queue is published every 100 ms or at 200 lines.
// The first `file.kt:line:col: error:` line is kept as the reason of a failure.
class BuildLogSink(private val buildId: Long, path: String, private val events: BuildEvents) {
    private val mu = Mutex()
    private val file: File = openFile(path, O_WRONLY or O_CREATE or O_APPEND, FileMode("600".toInt(8)))
    private var pending = mutableListOf<String>()
    private var diagnostic = ""
    private val stopCh = Chan<Boolean>()
    private val stopped = Chan<Boolean>()

    init {
        go { flusher() }
    }

    fun line(text: String) {
        mu.lock()
        try {
            file.write((text + "\n").toByteArray())
            pending.add(text)
            if (diagnostic == "" && isDiagnostic(text)) diagnostic = cleanDiagnostic(text)
            if (pending.size >= BUILD_LOG_BATCH_LINES) flush()
        } finally {
            mu.unlock()
        }
    }

    // The first compiler diagnostic seen, "" when there was none.
    fun firstDiagnostic(): String {
        mu.lock()
        val d = diagnostic
        mu.unlock()
        return d
    }

    // Stops the flusher, publishes the rest, closes the file.
    fun close() {
        stopCh.close()
        stopped.receive()
        mu.lock()
        try {
            flush()
            file.close()
        } finally {
            mu.unlock()
        }
    }

    private fun flusher() {
        val tick = ticker(BUILD_LOG_FLUSH_MS.milliseconds)
        var alive = true
        while (alive) {
            select {
                onTick(tick) {
                    mu.lock()
                    try {
                        flush()
                    } finally {
                        mu.unlock()
                    }
                }
                onReceive(stopCh) { _ -> alive = false }
            }
        }
        tick.stop()
        stopped.close()
    }

    // The callers hold mu.
    private fun flush() {
        if (pending.isEmpty()) return
        val batch = pending
        pending = mutableListOf<String>()
        events.log(buildId, batch)
    }
}
