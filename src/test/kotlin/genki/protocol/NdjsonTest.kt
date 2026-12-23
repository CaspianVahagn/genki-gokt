package genki.protocol

import go.bytes.Buffer
import go.io.pipe
import gokotlin.sync.WaitGroup
import kotlin.test.*

@Test
fun readerHandlesTwoMessagesInOneChunk() {
    val buf = Buffer()
    buf.writeString(encode(StageStart("a")) + "\n" + encode(RunEnd("ok")) + "\n")
    val r = NdjsonReader(buf)
    assertEquals(StageStart("a"), r.next())
    assertEquals(RunEnd("ok"), r.next())
    assertNull(r.next())
}

@Test
fun readerHandlesMessageSplitOverTwoChunks() {
    val line = encode(Log("s", "stdout", "split me please", false)) + "\n"
    val half = line.length / 2
    val (pr, pw) = pipe()
    go {
        pw!!.write(line.substring(0, half).toByteArray())
        pw.write(line.substring(half).toByteArray())
        pw.close()
    }
    val r = NdjsonReader(pr!!)
    assertEquals(Log("s", "stdout", "split me please", false), r.next())
    assertNull(r.next())
}

@Test
fun readerReportsBadLine() {
    val buf = Buffer()
    buf.writeString("garbage\n")
    assertFailsWith<ProtocolException> { NdjsonReader(buf).next() }
}

@Test
fun readerRejectsLineOver1MiB() {
    val buf = Buffer()
    buf.writeString(encode(Log("s", "stdout", "x".repeat(MAX_LINE_BYTES + 10), false)) + "\n")
    assertFailsWith<ProtocolException> { NdjsonReader(buf).next() }
}

@Test
fun writerIsGoroutineSafe() {
    val buf = Buffer()
    val w = NdjsonWriter(buf)
    val wg = WaitGroup()
    for (g in 0..3) {
        wg.add(1)
        go {
            for (i in 0..99) w.write(Log("g" + g, "stdout", "line " + i, false))
            wg.done()
        }
    }
    wg.wait()
    val r = NdjsonReader(buf)
    var n = 0
    val perStage = mutableMapOf<String, Int>()
    while (true) {
        val m = r.next() ?: break
        n++
        val l = m as Log
        perStage[l.stage] = (perStage[l.stage] ?: 0) + 1
    }
    assertEquals(400, n)
    for (g in 0..3) assertEquals(100, perStage["g" + g])
}
