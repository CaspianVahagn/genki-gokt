package genki.protocol

import go.bufio.*
import go.io.Reader
import go.io.Writer
import go.sync.Mutex

const val MAX_LINE_BYTES = 1 shl 20

// Reads one message per line from a Go io.Reader. Lines up to 1 MiB.
class NdjsonReader(r: Reader) {
    private val scanner: Scanner = newScanner(r)

    init {
        scanner.buffer(ByteArray(65536), MAX_LINE_BYTES)
    }

    // The next message, or null at EOF. ProtocolException on a bad line or read error (too long line included).
    fun next(): Message? {
        while (scanner.scan()) {
            val line = scanner.text()
            if (line.isBlank()) continue
            return decode(line)
        }
        val err = scanner.err()
        if (err != null) throw ProtocolException("read: " + err.message)
        return null
    }
}

// Writes one message per line to a Go io.Writer; safe for concurrent use.
class NdjsonWriter(private val w: Writer) {
    private val mu = Mutex()

    fun write(m: Message) {
        val bytes = (encode(m) + "\n").toByteArray()
        mu.lock()
        try {
            w.write(bytes)
        } finally {
            mu.unlock()
        }
    }
}
