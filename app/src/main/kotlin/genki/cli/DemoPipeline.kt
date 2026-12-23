package genki.cli

import genki.dsl.*

// Temporary showcase (P1-02, `genki demo-pipeline`): exercises the agent contract before P0-S1 lands.
// Shape: test → parallel[lint, build] → package, the package stage runs its step in an alpine:3 container (host sh with --no-docker).
fun demoPipeline(): Pipeline = definePipeline("demo") {
    param("env", default = "staging", choices = listOf("staging", "prod"))
    stage("test") { sh("echo test: env is set") }
    parallel {
        stage("lint") { sh("echo lint") }
        stage("build") { sh("echo build") }
    }
    stage("package") {
        docker("alpine:3") { sh("echo package") }
    }
}
