package genki.dsl.docker

import go.context.Context

// Shared by the tests of every package: src/testFixtures/kotlin, which only `gokt test` compiles (ADR-0052). Before v0.8.0-alpha each
// package kept its own copy (GK-029).


const val TEST_IMAGE = "alpine:3"

// A runner whose ping succeeded, or null when Docker is unreachable (the test then returns early and prints "skipped").
fun dockerForTest(ctx: Context): DockerRunner? {
    val d: DockerRunner
    try {
        d = openDocker(ctx)
    } catch (e: Exception) {
        println("skipped: docker unavailable")
        return null
    }
    if (!d.ping()) {
        println("skipped: docker unavailable")
        d.close()
        return null
    }
    return d
}
