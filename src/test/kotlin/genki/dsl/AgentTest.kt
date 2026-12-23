package genki.dsl

import genki.protocol.AgentGraph
import genki.protocol.StageNode
import go.encoding.json.unmarshal
import go.os.removeAll
import go.context.background
import gokotlin.concurrent.withCancel
import kotlin.test.*

// Agent CLI contract (spec 02 "Agent CLI contract"). Runs use LocalHost in a temp workspace; the socket path is in SocketHostTest.kt.

fun agentPipeline(): Pipeline = definePipeline("demo") {
    param("env", default = "staging", choices = listOf("staging", "prod"))
    stage("test") { sh("echo test " + param("env")) }
    parallel {
        stage("lint") { sh("echo lint") }
        stage("build") { sh("echo build") }
    }
    stage("package") { sh("echo package") }
}

@Test
fun describeIsStableAndParsesBackToTheGraph() {
    val p = agentPipeline()
    val first = describeJson(p)
    val second = describeJson(p)
    assertEquals(first, second)
    val back = StageNode()
    unmarshal(first.toByteArray(), back)
    assertEquals(describe(p.root), back)
    assertEquals(0, runAgent(listOf("--describe"), p))
}

// P7-01: --describe also names the declared params (the Sentinel validates a run's params against them); none declared is an empty list, not null.
@Test
fun describeNamesTheDeclaredParams() {
    val g = AgentGraph()
    unmarshal(describeJson(agentPipeline()).toByteArray(), g)
    assertEquals(listOf("env"), g.params)
    assertEquals("sequence", g.name)
    val none = AgentGraph()
    val bare = definePipeline("bare") { stage("a") { sh("true") } }
    assertTrue(describeJson(bare).contains("\"params\":[]"), describeJson(bare))
    unmarshal(describeJson(bare).toByteArray(), none)
    assertEquals(listOf<String>(), none.params)
    // an agent that predates the field reads as unknown (null)
    val old = AgentGraph()
    unmarshal("{\"name\":\"sequence\",\"children\":[]}".toByteArray(), old)
    assertNull(old.params)
}

@Test
fun paramAcceptedWhenInChoices() {
    val ws = dslTempWorkspace()
    val code = runAgent(listOf("--no-docker", "--workspace", ws, "--param", "env=prod"), agentPipeline())
    removeAll(ws)
    assertEquals(0, code)
}

@Test
fun paramOutsideChoicesExits3() {
    val ws = dslTempWorkspace()
    val code = runAgent(listOf("--no-docker", "--workspace", ws, "--param", "env=nope"), agentPipeline())
    removeAll(ws)
    assertEquals(3, code)
}

@Test
fun unknownParamExits3() {
    val ws = dslTempWorkspace()
    val code = runAgent(listOf("--no-docker", "--workspace", ws, "--param", "zone=eu"), agentPipeline())
    removeAll(ws)
    assertEquals(3, code)
}

@Test
fun unknownFlagExits3() {
    assertEquals(3, runAgent(listOf("--bogus"), agentPipeline()))
}

@Test
fun paramWithoutEqualsExits3() {
    assertEquals(3, runAgent(listOf("--param", "env"), agentPipeline()))
}

@Test
fun flagWithoutValueExits3() {
    assertEquals(3, runAgent(listOf("--only"), agentPipeline()))
}

@Test
fun onlyUnknownStageExits3() {
    val ws = dslTempWorkspace()
    val code = runAgent(listOf("--no-docker", "--workspace", ws, "--only", "nope"), agentPipeline())
    removeAll(ws)
    assertEquals(3, code)
}

@Test
fun failedRunExits1AndCancelledRunExits2() {
    val ws = dslTempWorkspace()
    val failing = definePipeline("f") { stage("a") { sh("exit 1") } }
    assertEquals(1, runAgent(listOf("--no-docker", "--workspace", ws), failing))
    val cancelled = definePipeline("c") { stage("a") { sh("echo a") } }
    val (ctx, cancel) = background().withCancel()
    cancel()
    assertEquals(RunStatus.Cancelled, execute(cancelled, LocalHost(ws, true, { _ -> }, { "n" }), RunOptions(workspace = ws, noDocker = true), ctx))
    removeAll(ws)
}

@Test
fun parseAgentFlagsReadsEveryFlag() {
    val f = parseAgentFlags(listOf("--param", "env=prod", "--param=zone=eu", "--only", "build", "--from=deploy", "--workspace", "/w", "--no-docker"))
    assertEquals("prod", f.params["env"])
    assertEquals("eu", f.params["zone"])
    assertEquals("build", f.only)
    assertEquals("deploy", f.from)
    assertEquals("/w", f.workspace)
    assertTrue(f.noDocker)
    assertFalse(f.describe)
}
