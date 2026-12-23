package genki.dsl

import genki.dsl.docker.TEST_IMAGE
import genki.dsl.docker.dockerForTest
import genki.dsl.docker.DockerRunner
import genki.dsl.docker.openDocker
import go.context.Context
import go.os.mkdirTemp
import go.os.removeAll
import go.context.background
import kotlin.test.*

// Integration: docker {} through the engine against the local daemon. Skips (prints "skipped") when Docker is unreachable.
// The probe is the shared fixture (genki.testkit).

@Test
fun dockerBlockRunsStepsInOneContainerAndRemovesIt() {
    val ctx = background()
    val probe = dockerForTest(ctx) ?: return
    probe.close()
    val ws = mkdirTemp("", "genki-dock-")
    val run = "test-engine-docker"
    val host = FakeHost()
    val p = definePipeline("dock") {
        stage("img") {
            docker(TEST_IMAGE) {
                sh("echo hi > /workspace/f")
                sh("cat /workspace/f")
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, runId = run))
    val msgs = host.messages()
    val d = dockerForTest(ctx)!!
    val left = d.containersWithLabel("genki.run", run).size
    d.close()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(logLines(msgs, "img", "stdout").contains("hi"), "stdout: " + logLines(msgs, "img", "stdout"))
    assertEquals(0, left)
}

@Test
fun failingDockerStepFailsStage() {
    val ctx = background()
    val probe = dockerForTest(ctx) ?: return
    probe.close()
    val ws = mkdirTemp("", "genki-dock-")
    val host = FakeHost()
    val p = definePipeline("dock") {
        stage("img") {
            docker(TEST_IMAGE) {
                sh("exit 5")
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, runId = "test-engine-docker-fail"))
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
}
