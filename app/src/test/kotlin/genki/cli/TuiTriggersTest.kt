package genki.cli

import genki.protocol.Log
import genki.protocol.RunEnd
import genki.sentinel.runs.RunDto
import genki.tui.Headless
import go.github.com.charmbracelet.x.ansi.strip
import go.os.setenv
import go.os.unsetenv
import kotlin.test.*

// Headless tests of P5-03: the Triggers screen, the agent builds list, the build log (live, with a highlighted diagnostic) and the
// "building agent" line of the RunView. Spec: docs/spec/09-tui.md (Triggers, Agent builds). Helpers: TuiScreensTest.kt (same package).

fun buildLogFrame(id: Int, vararg lines: String): ByteArray {
    var ls = ""
    for (l in lines) ls += (if (ls == "") "" else ",") + "\"" + l + "\""
    return ("{\"topic\":\"agentbuild:" + id.toString() + "\",\"type\":\"agentbuild.log\",\"payload\":{\"buildId\":" + id.toString() + ",\"lines\":[" + ls + "]}}").toByteArray()
}

fun buildUpdatedFrame(id: Int, status: String): ByteArray =
    ("{\"topic\":\"agentbuild:" + id.toString() + "\",\"type\":\"agentbuild.updated\",\"payload\":{\"id\":" + id.toString() + ",\"status\":\"" + status + "\"}}").toByteArray()

// One pump of the build feed: the messages of the frames go in as the feed would deliver them.
fun deliverBuildFrames(h: Headless, env: TuiEnv, feed: Chan<genki.protocol.Message>, vararg frames: ByteArray) {
    for (f in frames) {
        for (m in translateBuildFrame(f)) feed.send(m)
    }
    // One pump call; the pump the screen returns next (and the reload batch) is not run, it would wait for frames.
    val msg = buildFeedCmd(env.buildFeed!!, env.buildSession)!!()
    h.send(msg!!)
}

// The batch of the build log start (feed pump and the load of the whole log) is not run by deliver(): the load is sent by hand.
fun loadBuildLog(h: Headless, api: FakeApi, id: Long) {
    settle(h, BuildLogLoaded(id, api.buildLog(1, id)))
}

@Test
fun triggersScreenListsAddsTogglesAndDeletes() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "t")
    var f = strip(h.frame())
    assertTrue(f.contains("demo ─ triggers") && f.contains("[x]") && f.contains("poll") && f.contains("main") && f.contains("60 s") && f.contains("next "), f)

    // a: the form is prefilled (poll, the default branch, 60); add a cron trigger
    pressKey(h, "a")
    f = strip(h.frame())
    assertTrue(f.contains("New trigger of demo") && f.contains("poll▌") && f.contains("60"), f)
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "cron")
    pressKey(h, "enter")
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "* * * * *")
    pressKey(h, "enter")
    pressKey(h, "enter")
    typeText(h, "who=ci")
    pressKey(h, "enter")
    assertEquals(listOf("create cron|* * * * *|0|who=ci;"), api.trigLog)
    f = strip(h.frame())
    assertTrue(f.contains("triggers") && f.contains("cron") && f.contains("* * * * *"), "back on the table: " + f)

    // space disables the selected one, space again enables
    pressKey(h, "space")
    assertEquals("enable 1 false", api.trigLog[1])
    assertTrue(strip(h.frame()).contains("[ ]"), h.frame())
    pressKey(h, "space")
    assertEquals("enable 1 true", api.trigLog[2])

    // d asks first, any key but y keeps it
    pressKey(h, "d")
    assertTrue(strip(h.frame()).contains("delete trigger 1? y yes"), h.frame())
    pressKey(h, "x")
    assertEquals(3, api.trigLog.size)
    pressKey(h, "d")
    pressKey(h, "y")
    assertEquals("delete 1", api.trigLog[3])
    assertFalse(strip(h.frame()).contains("main"), h.frame())

    pressKey(h, "q")
    assertTrue(h.frame().contains("Last run"), h.frame())
}

@Test
fun theTriggerFormChecksTheInputAndShowsTheServersRefusal() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "t")
    pressKey(h, "a")
    // a kind that is neither
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "git")
    for (i in 0 until 3) pressKey(h, "enter")
    pressKey(h, "enter")
    assertTrue(h.frame().contains("kind is poll or cron"), h.frame())
    // back to the first field (tab wraps), fix the kind
    pressKey(h, "tab")
    for (i in 0 until 3) pressKey(h, "backspace")
    typeText(h, "poll")
    // a bad interval
    pressKey(h, "tab")
    pressKey(h, "tab")
    pressKey(h, "backspace")
    pressKey(h, "backspace")
    typeText(h, "x")
    pressKey(h, "tab")
    pressKey(h, "enter")
    assertTrue(h.frame().contains("interval is a number of seconds"), h.frame())
    assertEquals(0, api.trigLog.size)
    // a refusal of the server keeps the form and shows its message
    pressKey(h, "shift+tab")
    pressKey(h, "backspace")
    typeText(h, "5")
    pressKey(h, "tab")
    api.trigError = "intervalS must be at least 30 seconds for a poll trigger"
    pressKey(h, "enter")
    val f = strip(h.frame())
    assertTrue(f.contains("intervalS must be at least 30 seconds") && f.contains("New trigger of demo"), f)
    pressKey(h, "esc")
    assertTrue(strip(h.frame()).contains("demo ─ triggers"), h.frame())
}

@Test
fun agentBuildsListAndTheLogHighlightsADiagnostic() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "a")
    var f = strip(h.frame())
    assertTrue(f.contains("demo ─ agent builds") && f.contains("#3") && f.contains("✗ Failed") && f.contains("abcdef0") && f.contains("✓ Ready"), f)
    assertTrue(f.contains("Unresolved reference"), "the error column: " + f)

    // enter on the failed build: the whole log, the location in the error colour, the text unchanged
    unsetenv("NO_COLOR")
    pressKey(h, "enter")
    loadBuildLog(h, api, 3)
    assertEquals(0, api.buildFeeds.size, "a final build has no live feed")
    val raw = h.model.view().content
    f = strip(raw)
    assertTrue(f.contains("agent build #3") && f.contains("✗ Failed") && f.contains("gokt: building"), f)
    assertTrue(f.contains("Pipeline.kt:12:5: error: Unresolved reference 'foo'."), f)
    assertTrue(raw.contains("\u001b["), "styled")
    val errLine = raw.split("\n").first { it.contains("Pipeline.kt:12:5") }
    val plainLine = raw.split("\n").first { it.contains("gokt: building") }
    assertTrue(errLine.contains("\u001b[") && errLine != strip(errLine), "the diagnostic line carries colour: " + errLine)
    // the panel border is coloured (P8); the text between the borders is not
    val start = plainLine.indexOf(" gokt")
    val inner = plainLine.substring(start, plainLine.indexOf("\u001b[", start))
    assertEquals(strip(inner), inner, "an ordinary line has none")
    // NO_COLOR: same text, no escape sequence in the log lines
    setenv("NO_COLOR", "1")
    try {
        val l = h.model.view().content.split("\n").first { it.contains("Pipeline.kt:12:5") }
        assertFalse(l.contains("\u001b"), l)
    } finally {
        unsetenv("NO_COLOR")
    }

    pressKey(h, "q")
    assertTrue(strip(h.frame()).contains("agent builds"), h.frame())
    pressKey(h, "q")
    assertTrue(h.frame().contains("Last run"), h.frame())
}

@Test
fun aRunningBuildLogFollowsTheLiveFeedAndReloadsWhenItEnds() {
    val api = FakeApi()
    api.buildList = mutableListOf(AgentDtoBuilding(5))
    api.buildLogText = "gokt: doctor\n"
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "a")
    pressKey(h, "enter")
    loadBuildLog(h, api, 5)
    assertEquals(1, api.buildFeeds.size, "a running build is followed live")
    var f = strip(h.frame())
    assertTrue(f.contains("agent build #5") && f.contains("● Building") && f.contains("gokt: doctor"), f)

    deliverBuildFrames(h, env, api.buildFeeds[0], buildLogFrame(5, "compiling", "linking"), buildUpdatedFrame(5, "Verifying"))
    f = strip(h.frame())
    assertTrue(f.contains("compiling") && f.contains("linking") && f.contains("Verifying"), f)

    // the final status: the status shows and the whole log is loaded again (the feed ends)
    api.buildLogText = "gokt: doctor\ncompiling\nlinking\ndone\n"
    api.buildList = mutableListOf(genki.sentinel.api.AgentDto(id = 5, repoId = 1, source = "build", status = "Ready"))
    deliverBuildFrames(h, env, api.buildFeeds[0], buildUpdatedFrame(5, "Ready"))
    loadBuildLog(h, api, 5)
    f = strip(h.frame())
    assertTrue(f.contains("✓ Ready") && f.contains("done"), f)
    pressKey(h, "q")
    assertEquals(1, api.buildStopped)
}

fun AgentDtoBuilding(id: Long): genki.sentinel.api.AgentDto = genki.sentinel.api.AgentDto(id = id, repoId = 1, source = "build", status = "Building")

@Test
fun aPreparingRunShowsBuildingAgentAndLOpensItsLog() {
    val api = FakeApi()
    api.runList = mutableListOf(RunDto(id = 12, repoId = 1, number = 2, status = "Preparing", ref = "main", agentBuildId = 5))
    api.buildList = mutableListOf(AgentDtoBuilding(5))
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "enter")
    var f = strip(h.frame())
    assertTrue(f.contains("building agent (build 5) ...") && f.contains("l build log"), f)

    pressKey(h, "l")
    loadBuildLog(h, api, 5)
    f = strip(h.frame())
    assertTrue(f.contains("agent build #5") && f.contains("gokt: building"), f)
    assertEquals(1, api.buildFeeds.size)
    // the run view keeps reading its feed while the log is on top: the agent starts, the line goes
    val tr = RunTranslator(12, "demo #2")
    for (m in tr.frame(snapshotFrame("Running", "Running", 0).toByteArray()).messages) api.feeds[0].send(m)
    h.send(feedCmd(env.feed!!, env.session)!!()!!)
    pressKey(h, "q")
    f = strip(h.frame())
    assertTrue(f.contains("demo #2") && f.contains("build") && !f.contains("building agent"), f)
    assertEquals(1, api.buildStopped)
}

@Test
fun theBuildFrameTranslationGivesLinesStatusAndTheEnd() {
    val a = translateBuildFrame(buildLogFrame(5, "one", "two"))
    assertEquals(2, a.size)
    assertTrue(a[0] is Log && (a[0] as Log).line == "one" && (a[0] as Log).stage == "build")
    val b = translateBuildFrame(buildUpdatedFrame(5, "Verifying"))
    assertEquals(1, b.size)
    assertTrue(b[0] is Log && (b[0] as Log).stage == "status" && (b[0] as Log).stream == "Verifying")
    val c = translateBuildFrame(buildUpdatedFrame(5, "Failed"))
    assertEquals(2, c.size)
    assertTrue(c[1] is RunEnd && (c[1] as RunEnd).status == "Failed")
    assertEquals(0, translateBuildFrame("{\"type\":\"pong\"}".toByteArray()).size)
}
