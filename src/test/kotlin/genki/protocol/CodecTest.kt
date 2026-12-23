package genki.protocol

import kotlin.test.*

private fun samples(): List<Message> = listOf(
    Hello(1, "demo", "0.1.0", StageNode("sequence", listOf(StageNode("a", listOf(), false), StageNode("parallel", listOf(StageNode("b"), StageNode("c")), true)), false)),
    Welcome("run-1", mapOf("env" to "prod", "x" to "y"), "/tmp/ws", listOf("s3cret", "tok")),
    Reject("protocol mismatch"),
    StageStart("build"),
    StageEnd("build", "Succeeded", 1234L),
    StepStart("build", 2, "go build ./..."),
    StepEnd("build", 2, 1),
    Log("build", "stdout", "héllo \"quoted\" \\ wörld", true),
    ArtifactMsg("dist/genki", 4096L, "abc123"),
    Request(7L, "secret", "GH_TOKEN", mapOf("a" to "b")),
    Response(7L, true, "value", ""),
    Cancel("user"),
    RunEnd("Succeeded"),
)

@Test
fun everyMessageRoundTrips() {
    val all = samples()
    assertEquals(13, all.size)
    for (m in all) {
        val line = encode(m, 42L)
        assertFalse(line.contains("\n"), line)
        assertTrue(line.startsWith("{\"v\":1,\"type\":\"" + m.type + "\",\"ts\":42,"), line)
        assertEquals(m, decode(line), line)
    }
}

@Test
fun emptyCollectionsRoundTrip() {
    val m = Welcome("r", mapOf(), "w", listOf())
    assertEquals(m, decode(encode(m)))
    val h = Hello(1, "p", "v", StageNode("root", listOf(), false))
    assertEquals(h, decode(encode(h)))
}

@Test
fun encodedLineHasEnvelopeFields() {
    val line = encode(RunEnd("Failed"), 99L)
    assertEquals("{\"v\":1,\"type\":\"run.end\",\"ts\":99,\"status\":\"Failed\"}", line)
}

@Test
fun envelopeIsReadable() {
    val env = decodeEnvelope(encode(Cancel("x"), 5L))
    assertEquals(1, env.v)
    assertEquals("cancel", env.type)
    assertEquals(5L, env.ts)
}

@Test
fun unknownTypeIsProtocolException() {
    assertFailsWith<ProtocolException> { decode("{\"v\":1,\"type\":\"nope\",\"ts\":1}") }
}

@Test
fun missingTypeIsProtocolException() {
    assertFailsWith<ProtocolException> { decode("{\"v\":1,\"ts\":1}") }
}

@Test
fun invalidJsonIsProtocolException() {
    assertFailsWith<ProtocolException> { decode("not json") }
    assertFailsWith<ProtocolException> { decode("") }
    assertFailsWith<ProtocolException> { decode("{\"v\":1,\"type\":\"log\",\"line\":5}") }
}
