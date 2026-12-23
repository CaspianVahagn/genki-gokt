package genki.dsl.docker

import go.io.Writer

// An io.Writer that splits the bytes Go writes into lines and calls onLine(stream, line) for each complete line.
// Used as the destOut / destErr of stdcopy.StdCopy (docs/spec/02-pipeline-dsl.md#stage-execution: log per line, stream tagged).
// Bytes are buffered until the newline, so a multi-byte UTF-8 character split across two writes decodes correctly.
class LineWriter(private val stream: String, private val onLine: (String, String) -> Unit) : Writer {
    private val pending = mutableListOf<Byte>()

    // Message of the first exception onLine threw. Kept, not rethrown: an exception must never escape into Go (P0-S4).
    var failure: String = ""

    override fun write(p: ByteArray): Int {
        for (b in p) {
            if (b.toInt() == 10) {
                emit()
            } else {
                pending.add(b)
            }
        }
        return p.size
    }

    // Emits the trailing partial line, if any. Call once after the stream has ended.
    fun flush() {
        if (pending.isNotEmpty()) emit()
    }

    private fun emit() {
        var line = pending.decodeToString()
        pending.clear()
        if (line.endsWith("\r")) line = line.dropLast(1)
        try {
            onLine(stream, line)
        } catch (e: Exception) {
            if (failure == "") failure = e.message ?: "onLine threw"
        }
    }
}
