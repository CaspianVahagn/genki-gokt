package genki.sentinel.runs

import go.os.File
import go.os.FileMode
import go.os.O_APPEND
import go.os.O_CREATE
import go.os.O_WRONLY
import go.os.mkdirAll
import go.os.openFile
import go.sync.Mutex
import go.time.now
import gokotlin.concurrent.*
import gokotlin.json.toJson
import gokotlin.json.decodeJson
import gokotlin.fs.readText

// The logs of one run (spec 11 "Files beside SQLite", spec 08 "Log batching"). Lines arrive already masked (RunHost masks before onEvent).
// append(): the line goes to logs/<runId>/<stage>.ndjson at once ({"n":1,"ts":..,"s":"stdout","l":".."}) and is queued for the hub; the queue is
// published every 50 ms or when it reaches 500 lines, per stage. The file is written before the batch is published (the WebSocket backfill relies on it).
// stage_run.line_count is reported at most every 500 ms and at the end of a stage.
const val LOG_FLUSH_MS = 50
const val LOG_BATCH_LINES = 500
const val LINECOUNT_EVERY_TICKS = 10

class LogSink(private val runId: Long, private val home: String, private val writer: RunWriter, private val events: EventSink) {
    private val mu = Mutex()
    private val files = mutableMapOf<String, File>()
    private val counts = mutableMapOf<String, Long>()
    private val pending = mutableMapOf<String, MutableList<LogLine>>()
    private val unreported = mutableSetOf<String>()
    private val stopCh = Chan<Boolean>()
    private val stopped = Chan<Boolean>()

    init {
        mkdirAll(home + "/logs/" + runId.toString(), FileMode("700".toInt(8)))
        go { flusher() }
    }

    fun append(stage: String, stream: String, line: String) {
        mu.lock()
        try {
            val name = nameOf(stage)
            val n = (counts[name] ?: 0L) + 1L
            counts[name] = n
            val entry = LogLine(n, now().unixMilli(), stream, line)
            fileOf(name).write((entry.toJson() + "\n").toByteArray())
            val list = pending[name] ?: mutableListOf<LogLine>()
            list.add(entry)
            pending[name] = list
            unreported.add(name)
            if (list.size >= LOG_BATCH_LINES) flushStage(name)
        } finally {
            mu.unlock()
        }
    }

    // The stage is over: publish what is queued and report its line count now.
    fun endStage(stage: String) {
        mu.lock()
        try {
            val name = nameOf(stage)
            flushStage(name)
            reportCount(name)
        } finally {
            mu.unlock()
        }
    }

    // Stops the flusher, publishes the rest, reports every line count and closes the files.
    fun close() {
        stopCh.close()
        stopped.receive()
        mu.lock()
        try {
            flushAll()
            for (name in unreported.toList()) reportCount(name)
            for (f in files.values) {
                try {
                    f.close()
                } catch (e: Exception) {
                    // already closed
                }
            }
            files.clear()
        } finally {
            mu.unlock()
        }
    }

    private fun flusher() {
        val tick = ticker(LOG_FLUSH_MS.milliseconds)
        var ticks = 0
        var alive = true
        while (alive) {
            select {
                onTick(tick) {
                    ticks++
                    mu.lock()
                    try {
                        flushAll()
                        if (ticks % LINECOUNT_EVERY_TICKS == 0) {
                            for (name in unreported.toList()) reportCount(name)
                        }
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

    // The callers hold mu from here on.
    private fun flushAll() {
        for (name in pending.keys.toList()) flushStage(name)
    }

    private fun flushStage(name: String) {
        val list = pending[name] ?: return
        if (list.isEmpty()) return
        pending[name] = mutableListOf<LogLine>()
        events.publishLog(logTopic(runId, name), LogBatch(runId, name, list))
    }

    private fun reportCount(name: String) {
        unreported.remove(name)
        writer.lineCount(runId, name, counts[name] ?: 0L)
    }

    private fun fileOf(name: String): File {
        val f = files[name]
        if (f != null) return f
        val opened = openFile(home + "/" + stageLogPath(runId, name), O_WRONLY or O_CREATE or O_APPEND, FileMode("600".toInt(8)))
        files[name] = opened
        return opened
    }

    private fun nameOf(stage: String): String = if (stage == "") "_run" else stage
}

// The lines of a stage log with n > after, at most limit of them. A line still being written (no newline yet) is not returned.
// An absent file is no lines. Reads the whole file: fine for a POC, a seekable index is the next step for big logs.
fun readLogLines(path: String, after: Long, limit: Long): List<LogLine> {
    val text = try {
        readText(path)
    } catch (e: Exception) {
        return listOf()
    }
    val out = mutableListOf<LogLine>()
    val parts = text.split("\n")
    // The last element is what follows the final newline: empty, or a partial line.
    for (i in 0 until parts.size - 1) {
        if (out.size.toLong() >= limit) break
        val e = LogLine()
        try {
            (parts[i]).decodeJson(e)
        } catch (x: Exception) {
            continue
        }
        if (e.n > after) out.add(e)
    }
    return out
}
