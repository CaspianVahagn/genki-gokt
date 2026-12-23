package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.runs.RunDto
import genki.tui.Headless
import go.github.com.charmbracelet.x.ansi.strip
import go.time.now
import go.time.unixMilli
import kotlin.test.*

// P8: the Dashboard (spec 09 "Dashboard"): the home screen after Connect, its panels, the menu, enter on a job / repo / agent and the way back,
// the run progress bar from the repo's history. Helpers: TuiScreensTest.kt (FakeApi, dashboardModel, pressKey) and TuiPolishTest.kt (sized).

// Runs of two repos: demo #3 running, #2 and #1 succeeded in 60 s and 120 s (average 1:30), other #1 failed.
fun dashApi(): FakeApi {
    val api = FakeApi()
    api.admin = true
    // started 45 s ago: half of the average
    val started = now().unixMilli() - 45_000
    api.runList = mutableListOf(
        RunDto(id = 14, repoId = 1, number = 3, status = "Running", ref = "main", commitSha = "3f2c1a9d77", startedAt = started),
        RunDto(id = 13, repoId = 2, number = 1, status = "Failed", ref = "trunk", startedAt = 1_000, finishedAt = 5_000),
        RunDto(id = 12, repoId = 1, number = 2, status = "Succeeded", ref = "main", startedAt = 1_000, finishedAt = 61_000),
        RunDto(id = 11, repoId = 1, number = 1, status = "Succeeded", ref = "main", startedAt = 1_000, finishedAt = 121_000, startedBy = 7),
    )
    return api
}

@Test
fun connectOpensTheDashboardWithItsPanels() {
    val api = dashApi()
    val h = dashboardModel(fakeEnv(api), CREDS)
    h.send(sized(120, 34))
    val f = h.frame()
    assertTrue(f.contains("genki ─ dashboard") && f.contains("1 Dashboard") && f.contains("2 Repos") && f.contains("3 Secrets"), f)
    assertTrue(f.contains("Jobs ─ 1 active") && lineOf(f, "demo #3").contains("Running"), f)
    assertTrue(f.contains("Sentinel") && f.contains("1 running") && f.contains("success 67%") && f.contains("webhook Running"), f)
    // Repos: last run, history strip (one square per run), success rate and average of demo
    val demo = lineOf(f, "● Running #2")
    assertTrue(demo.contains("■■■") && demo.contains("100%") && demo.contains("1:30"), demo)
    assertTrue(f.contains("Agents") && lineOf(f, "#3").contains("demo") && f.contains("Recent runs") && lineOf(f, "other #1").contains("✗ Failed"), f)
    assertFalse(f.contains("gk_secret_token"))
}

@Test
fun aNonAdminHasNoSecretsInTheMenu() {
    val api = dashApi()
    api.admin = false
    val h = dashboardModel(fakeEnv(api), CREDS)
    assertFalse(h.frame().contains("3 Secrets"), h.frame())
    pressKey(h, "3")
    assertTrue(h.frame().contains("secrets are managed by admins"), h.frame())
}

@Test
fun theMenuSwitchesScreensAndQOnReposComesBack() {
    val api = dashApi()
    val h = dashboardModel(fakeEnv(api), CREDS)
    pressKey(h, "2")
    assertTrue(h.frame().contains("genki ─ repos") && h.frame().contains("Branch"), h.frame())
    pressKey(h, "3")
    assertTrue(h.frame().contains("Secrets ─ values are never shown"), h.frame())
    pressKey(h, "1")
    assertTrue(h.frame().contains("Jobs ─ 1 active"), h.frame())
    pressKey(h, "2")
    pressKey(h, "q")
    assertTrue(h.frame().contains("genki ─ dashboard"), h.frame())
}

@Test
fun enterOnAJobOpensItsRunViewAndQReturnsToTheDashboard() {
    val api = dashApi()
    val env = fakeEnv(api)
    val h = dashboardModel(env, CREDS)
    h.send(sized(120, 34))
    pressKey(h, "enter")
    assertEquals(1, api.feeds.size, "the feed of the job's run opened")
    // the history of demo (the runs of the repo, not this one): average 1:30, so a progress bar in the top bar.
    // GK-068: the batch openRun returns (clock, feed, history) is not run by deliver(), so its history message is sent here.
    h.send(RunHistory(env.session, averageRunMs(api.runs(1), 14)))
    val top = h.frame().split("\n")[0]
    assertTrue(top.contains("demo #3") && top.contains("avg 1:30") && top.contains("━"), top)
    pressKey(h, "q")
    assertEquals(1, api.stopped)
    assertTrue(h.frame().contains("genki ─ dashboard"), h.frame())
}

@Test
fun tabMovesBetweenPanelsAndEnterOpensRepoAndAgent() {
    val api = dashApi()
    val h = dashboardModel(fakeEnv(api), CREDS)
    h.send(sized(120, 34))
    // Jobs -> Repos: enter opens the Runs of demo
    pressKey(h, "tab")
    pressKey(h, "enter")
    assertTrue(h.frame().contains("demo ─ runs"), h.frame())
    pressKey(h, "1")
    // the focus stays on Repos; -> Agents: enter on build #3 opens its log; q comes back to the Dashboard
    pressKey(h, "tab")
    pressKey(h, "enter")
    loadBuildLog(h, api, 3)
    assertTrue(h.frame().contains("agent build #3"), h.frame())
    pressKey(h, "q")
    assertTrue(h.frame().contains("genki ─ dashboard"), h.frame())
}

@Test
fun theFirstRunOfARepoHasNoProgressBar() {
    val api = FakeApi()
    api.runList = mutableListOf(RunDto(id = 1, repoId = 1, number = 1, status = "Running", ref = "main", startedAt = 1_000))
    val h = dashboardModel(fakeEnv(api), CREDS)
    h.send(sized(120, 34))
    assertFalse(lineOf(h.frame(), "demo #1").contains("━"), h.frame())
    pressKey(h, "enter")
    h.send(RunHistory(1, averageRunMs(api.runs(1), 1)))
    val top = h.frame().split("\n")[0]
    assertFalse(top.contains("━") || top.contains("avg"), top)
}

@Test
fun theDashboardScrollsALongRunList() {
    val api = FakeApi()
    val runs = mutableListOf<RunDto>()
    for (i in 40 downTo 1) runs.add(RunDto(id = i.toLong(), repoId = 1, number = i.toLong(), status = "Succeeded", ref = "main", startedAt = 1_000, finishedAt = 31_000))
    api.runList = runs
    api.buildList = mutableListOf(AgentDto(id = 1, repoId = 1, source = "build", status = "Ready"))
    val h = dashboardModel(fakeEnv(api), CREDS)
    h.send(sized(80, 24))
    pressKey(h, "tab")
    pressKey(h, "tab")
    for (i in 0 until 30) pressKey(h, "j")
    val f = h.frame()
    // the selection (#10) is visible, the newest runs scrolled away, the range in the bottom edge
    assertTrue(lineOf(f, "demo #10").startsWith("▸") && !f.contains("demo #40 ") && f.contains("/40"), f)
    for (l in strip(f).split("\n")) assertTrue(l.runeCount() <= 80, l)
    assertTrue(strip(f).split("\n").size <= 24, f)
}
