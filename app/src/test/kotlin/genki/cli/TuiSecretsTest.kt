package genki.cli

import genki.sentinel.api.SecretDto
import genki.tui.Headless
import kotlin.test.*

// Headless tests of P4-04: the input prompt of the RunView over canned WebSocket frames, the Secrets and Bindings screens over a fake API.
// Spec: docs/spec/09-tui.md (Input prompt, Secrets, Bindings). The helpers are those of TuiScreensTest (same package).

fun inputRequestedFrame(id: Int, stage: String, prompt: String): String =
    "{\"topic\":\"run:12\",\"type\":\"input.requested\",\"payload\":{\"id\":" + id.toString() + ",\"runId\":12,\"stage\":\"" + stage +
        "\",\"prompt\":\"" + prompt + "\",\"status\":\"open\"}}"

fun inputAnsweredFrame(id: Int, stage: String, status: String): String =
    "{\"topic\":\"run:12\",\"type\":\"input.answered\",\"payload\":{\"id\":" + id.toString() + ",\"runId\":12,\"stage\":\"" + stage +
        "\",\"prompt\":\"deploy?\",\"status\":\"" + status + "\"}}"

fun runUpdatedFrame(status: String): String =
    "{\"topic\":\"run:12\",\"type\":\"run.updated\",\"payload\":{\"id\":12,\"number\":2,\"status\":\"" + status + "\"}}"

// Repos -> Runs -> RunView of run #2 (a feed is open), the snapshot of a running build stage delivered.
fun openRunView(api: FakeApi): Triple<Headless, TuiEnv, RunTranslator> {
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "enter")
    val tr = RunTranslator(12, "demo #2")
    deliverFrames(h, env, tr, api.feeds[0], snapshotFrame("Running", "Running", 0))
    return Triple(h, env, tr)
}

@Test
fun inputRequestedShowsThePromptBarAndYPostsApprove() {
    val api = FakeApi()
    val (h, env, tr) = openRunView(api)
    assertFalse(h.frame().contains("y approve"), "no bar without a request")

    // the stage goes WaitingInput, then the request arrives
    deliverFrames(h, env, tr, api.feeds[0], stageFrame("WaitingInput", 0), runUpdatedFrame("WaitingInput"), inputRequestedFrame(5, "build", "deploy?"))
    var f = h.frame()
    assertTrue(f.contains("⏸ deploy?  y approve  n reject"), f)
    assertTrue(f.contains("⏸ build"), "the stage card shows WaitingInput: " + f)

    // y: POST .../runs/2/input/5 {approve: true}; the bar waits for the Sentinel's word
    pressKey(h, "y")
    assertEquals(listOf("2/5/true"), api.answers)
    f = h.frame()
    assertTrue(f.contains("⏸ deploy?  answering…") && !f.contains("y approve"), f)
    // a second y does not post again
    pressKey(h, "y")
    assertEquals(1, api.answers.size)

    // the next run.updated (the run is Running again) takes the bar away
    deliverFrames(h, env, tr, api.feeds[0], runUpdatedFrame("Running"))
    f = h.frame()
    assertFalse(f.contains("⏸ deploy?"), f)
    assertFalse(f.contains("answering"), f)
}

@Test
fun nRejectsAndInputAnsweredClosesThePrompt() {
    val api = FakeApi()
    val (h, env, tr) = openRunView(api)
    deliverFrames(h, env, tr, api.feeds[0], inputRequestedFrame(6, "build", "ship it?"))
    assertTrue(h.frame().contains("ship it?  y approve  n reject"), h.frame())
    pressKey(h, "n")
    assertEquals(listOf("2/6/false"), api.answers)
    // another user answered it first: input.answered closes the bar
    deliverFrames(h, env, tr, api.feeds[0], inputAnsweredFrame(6, "build", "rejected"))
    assertFalse(h.frame().contains("ship it?"), h.frame())
}

@Test
fun aFailedAnswerOffersTheKeysAgain() {
    val api = FakeApi()
    api.answerError = "input request already answered"
    val (h, env, tr) = openRunView(api)
    deliverFrames(h, env, tr, api.feeds[0], inputRequestedFrame(7, "build", "deploy?"))
    pressKey(h, "y")
    val f = h.frame()
    assertTrue(f.contains("input request already answered"), f)
    assertTrue(f.contains("y approve  n reject"), "the keys are back: " + f)
}

@Test
fun anOpenRequestInTheSnapshotShowsAfterAReconnect() {
    val api = FakeApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "enter")
    val tr = RunTranslator(12, "demo #2")
    val snap = "{\"topic\":\"run:12\",\"type\":\"snapshot\",\"payload\":{\"run\":{\"id\":12,\"status\":\"WaitingInput\"}," +
        "\"stages\":[{\"name\":\"build\",\"parentPath\":\"sequence\",\"ord\":0,\"status\":\"WaitingInput\",\"lineCount\":0,\"startedAt\":1000}]," +
        "\"graph\":{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"}]}," +
        "\"inputs\":[{\"id\":9,\"runId\":12,\"stage\":\"build\",\"prompt\":\"deploy?\",\"status\":\"open\"}]}}"
    deliverFrames(h, env, tr, api.feeds[0], snap)
    assertTrue(h.frame().contains("⏸ deploy?  y approve  n reject"), h.frame())
}

fun adminModel(api: FakeApi): Headless {
    api.admin = true
    return startedModel(fakeEnv(api), CREDS)
}

@Test
fun secretsScreenAddsAReplacesAndDeletesWithoutShowingTheValue() {
    val api = FakeApi()
    api.secretList = mutableListOf(SecretDto(id = 1, name = "API_KEY", scope = "global", kekVersion = 1))
    val h = adminModel(api)
    pressKey(h, "s")
    var f = h.frame()
    assertTrue(f.contains("Secrets") && f.contains("API_KEY") && f.contains("global") && f.contains("key v1"), f)

    // a: the form; the value is typed into the masked field and never drawn
    pressKey(h, "a")
    typeText(h, "DEMO_TOKEN")
    pressKey(h, "enter")
    typeText(h, "hunter2-secret")
    f = h.frame()
    assertFalse(f.contains("hunter2"), "the value is masked: " + f)
    assertTrue(f.contains("••••••••••••••"), f)
    pressKey(h, "enter")
    typeText(h, "demo")
    pressKey(h, "enter")
    assertEquals(listOf("DEMO_TOKEN|1|hunter2-secret"), api.puts)
    f = h.frame()
    assertTrue(f.contains("Secrets") && f.contains("DEMO_TOKEN") && f.contains("demo"), "the table lists the repo scope by name: " + f)
    assertFalse(f.contains("hunter2"), f)

    // the form is empty the next time, the value does not linger in the state
    pressKey(h, "a")
    f = h.frame()
    assertFalse(f.contains("hunter2") || f.contains("•"), f)
    pressKey(h, "esc")

    // an unknown repo scope is refused before anything is sent
    pressKey(h, "a")
    typeText(h, "X")
    pressKey(h, "enter")
    typeText(h, "v")
    pressKey(h, "enter")
    typeText(h, "nope")
    pressKey(h, "enter")
    assertEquals(1, api.puts.size)
    assertTrue(h.frame().contains("no repo named nope"), h.frame())
    pressKey(h, "esc")

    // d asks first: any key but y keeps it
    pressKey(h, "j")
    pressKey(h, "d")
    assertTrue(h.frame().contains("delete DEMO_TOKEN? y yes"), h.frame())
    pressKey(h, "x")
    assertEquals(0, api.deleted.size)
    pressKey(h, "d")
    pressKey(h, "y")
    assertEquals(listOf("DEMO_TOKEN|1"), api.deleted)
    assertFalse(h.frame().contains("DEMO_TOKEN"), h.frame())

    // q: back to Repos
    pressKey(h, "q")
    assertTrue(h.frame().contains("Last run"), h.frame())
}

@Test
fun aNonAdminPressingSGetsANoticeNotACrash() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "s")
    val f = h.frame()
    assertTrue(f.contains("secrets are managed by admins") && f.contains("Last run"), f)
}

@Test
fun bindingsScreenTogglesTheBindingByName() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "b")
    var f = h.frame()
    assertTrue(f.contains("demo ─ secret bindings") && f.contains("[ ]") && f.contains("API_KEY") && f.contains("DEMO_TOKEN"), f)
    pressKey(h, "j")
    pressKey(h, "space")
    assertTrue(api.boundNames.contains("DEMO_TOKEN"))
    assertTrue(h.frame().contains("[x]"), h.frame())
    pressKey(h, "space")
    assertFalse(api.boundNames.contains("DEMO_TOKEN"))
    assertFalse(h.frame().contains("[x]"), h.frame())
    pressKey(h, "q")
    assertTrue(h.frame().contains("Last run"), h.frame())
}
