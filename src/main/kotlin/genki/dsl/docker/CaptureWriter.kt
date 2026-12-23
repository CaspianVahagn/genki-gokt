package genki.dsl.docker

import go.io.Writer

// Largest stdout that execOutput keeps (spec 02, Stage execution). More is dropped and remembered: the step fails at its end.
const val MAX_CAPTURE = 10 * 1024 * 1024

// An io.Writer that keeps the bytes it is given up to MAX_CAPTURE, in chunks (no per-byte boxing), and reports whether it dropped any.
// Write never fails: an error here would end the copy of the stream in Go.
class CaptureWriter : Writer {
    private val chunks = mutableListOf<ByteArray>()
    private var size = 0
    private var dropped = false

    override fun write(p: ByteArray): Int {
        val room = MAX_CAPTURE - size
        val take = if (p.size > room) room else p.size
        if (take < p.size) dropped = true
        if (take > 0) {
            chunks.add(p.copyOfRange(0, take))
            size += take
        }
        return p.size
    }

    // True when some bytes were dropped (the output was over MAX_CAPTURE).
    fun overflowed(): Boolean = dropped

    // The kept bytes as text, without the line breaks at its end.
    fun text(): String {
        val all = ByteArray(size)
        var pos = 0
        for (c in chunks) {
            for (i in 0 until c.size) {
                all[pos] = c[i]
                pos += 1
            }
        }
        var s = all.decodeToString()
        while (s.endsWith("\n") || s.endsWith("\r")) s = s.dropLast(1)
        return s
    }
}
