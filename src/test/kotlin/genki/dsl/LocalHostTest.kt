package genki.dsl

import genki.protocol.*
import go.os.ModePerm
import go.os.mkdirAll
import go.os.removeAll
import go.os.writeFile
import kotlin.test.*

// Writes <ws>/.genki/<rel> with content, creating directories.
fun writeWorkspaceFile(ws: String, rel: String, content: String) {
    val full = ws + "/.genki/" + rel
    val slash = full.lastIndexOf("/")
    mkdirAll(full.substring(0, slash), ModePerm)
    writeFile(full, content.toByteArray(), ModePerm)
}

@Test
fun localHostMasksSecretInEveryPrintedForm() {
    val ws = dslTempWorkspace()
    writeWorkspaceFile(ws, "secrets.local.env", "# deploy\nDEPLOY_KEY=s3cr3t-value\n")
    val printed = mutableListOf<String>()
    val host = LocalHost(ws, false, { s -> printed.add(s) }, { "n" })
    val p = definePipeline("demo") {
        stage("deploy") {
            val k = secret("DEPLOY_KEY")
            sh("echo value " + k)
            sh("printf %s " + k + " | base64")
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    val all = printed.joinToString("\n")
    assertFalse(all.contains("s3cr3t-value"), "raw secret printed: " + all)
    assertFalse(all.contains("czNjcjN0LXZhbHVl"), "base64 secret printed: " + all)
    assertTrue(all.contains("***"), "mask missing: " + all)
    assertTrue(all.contains("[deploy] start"))
    assertTrue(all.contains("[deploy] succeeded"))
}

@Test
fun localHostPrintsMaskedLinesDirectly() {
    val printed = mutableListOf<String>()
    val host = LocalHost("/tmp", false, { s -> printed.add(s) }, { "n" })
    host.addMask("hunter2")
    host.emit(Log("build", "stderr", "password is hunter2"))
    host.emit(StageEnd("build", "failed", 12))
    assertEquals(listOf("[build] ! password is ***", "[build] failed (12 ms)"), printed)
}

@Test
fun dataIsReadFromDataDirectory() {
    val ws = dslTempWorkspace()
    writeWorkspaceFile(ws, "data/hosts/prod", "10.0.0.1\n")
    val printed = mutableListOf<String>()
    val host = LocalHost(ws, true, { s -> printed.add(s) }, { "n" })
    val p = definePipeline("demo") {
        stage("deploy") {
            val h = data("hosts/prod")
            input("Deploy to prod?")
            sh("echo host " + h)
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(printed.contains("[deploy] host 10.0.0.1"), "printed: " + printed)
    assertTrue(printed.contains("[input] Deploy to prod? (auto-approved)"), "printed: " + printed)
}

@Test
fun inputRejectedFailsStage() {
    val ws = dslTempWorkspace()
    val printed = mutableListOf<String>()
    val host = LocalHost(ws, false, { s -> printed.add(s) }, { "n" })
    val p = definePipeline("demo") { stage("gate") { input("Ship it?") } }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
}

@Test
fun inputApprovedOnStdinAnswerY() {
    val ws = dslTempWorkspace()
    val printed = mutableListOf<String>()
    val host = LocalHost(ws, false, { s -> printed.add(s) }, { "y" })
    val p = definePipeline("demo") { stage("gate") { input("Ship it?") } }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
}

@Test
fun missingSecretThrowsRequestErrorInHost() {
    val ws = dslTempWorkspace()
    val host = LocalHost(ws, true, { _ -> }, { "n" })
    val err = assertFailsWith<GenkiRequestError> { host.request("secret", "MISSING", mapOf()) }
    removeAll(ws)
    assertTrue(err.message!!.contains("MISSING"))
}

@Test
fun actionRunsWithArgsAsEnvironment() {
    val ws = dslTempWorkspace()
    writeWorkspaceFile(ws, "actions/notify", "#!/bin/sh\necho \"channel=\$GENKI_ARG_CHANNEL\"\n")
    val printed = mutableListOf<String>()
    val host = LocalHost(ws, true, { s -> printed.add(s) }, { "n" })
    val p = definePipeline("demo") {
        stage("tell") { action("notify", mapOf("channel" to "#ci")) }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(printed.contains("[action notify] channel=#ci"), "printed: " + printed)
}
