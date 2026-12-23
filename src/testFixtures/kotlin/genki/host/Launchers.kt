package genki.host

import go.os.executable

// Shared by the tests of every package: src/testFixtures/kotlin, which only `gokt test` compiles (ADR-0052). Before v0.8.0-alpha each
// package kept its own copy (GK-029).


// Starts the test binary as the agent instead of spec.binary: the test package's `@Test fun childAgent()` sees GENKI_TEST_CHILD and runs
// the pipeline of that name with runAgent, on the real socket and in its own process group like a built agent.
class ChildLauncher(private val pipeline: String) : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess {
        val env = spec.env.toMutableList()
        env.add("GENKI_TEST_CHILD=" + pipeline)
        env.add("GENKI_TEST_CHILD_ARGS=" + spec.args.joinToString("\n"))
        return startAgent(AgentSpec(executable(), listOf("-test.run=^TestChildAgent$", "-test.count=1"), env, spec.dir, spec.logPath))
    }
}

// A launcher for tests that never start a run.
class NoLauncher : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess = throw Exception("not used")
}
