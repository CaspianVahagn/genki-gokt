import genki.dsl.*

// The long example (P8): 21 stages to exercise the TUI's panels and scrolling (spec 09). After checkout, deps and compile the
// pipeline forks into two branches of very different length: the test branch runs 10 stages one after the other, the docs branch 2.
// The release stages run after both. Every step is a host shell (no Docker), so `genki local examples/long` runs anywhere in about a minute.
//
//   checkout -> deps -> compile -+-> unit -> integration -> contract -> e2e-setup -> e2e-chrome -> e2e-firefox -> perf -> security-scan -> sbom -> coverage -+-> package -> sign -> publish -> smoke-test -> deploy-staging -> notify
//                                +-> lint -> docs ---------------------------------------------------------------------------------------------------------+

// A step that prints `lines` numbered lines, one every `pause` seconds (sh sleep syntax).
fun StageScope.work(what: String, lines: Int, pause: String) {
    sh("for i in \$(seq 1 " + lines.toString() + "); do echo \"" + what + " \$i/" + lines.toString() + "\"; sleep " + pause + "; done")
}

fun main() = pipeline("long") {
    param("target", default = "staging", choices = listOf("staging", "prod"))
    stage("checkout") { work("fetching objects", 5, "0.2") }
    stage("deps") { work("downloading module", 12, "0.15") }
    stage("compile") {
        work("compiling package", 20, "0.1")
        sh("echo 'warning: 2 deprecated calls' >&2")
    }
    parallel {
        // the long branch: ten test stages in a row
        sequence {
            stage("unit") { work("unit test", 40, "0.05") }
            stage("integration") { work("integration case", 15, "0.2") }
            stage("contract") { work("contract check", 8, "0.25") }
            stage("e2e-setup") { work("starting service", 6, "0.3") }
            stage("e2e-chrome") { work("chrome spec", 30, "0.1") }
            stage("e2e-firefox") { work("firefox spec", 30, "0.1") }
            stage("perf") {
                work("load step", 10, "0.3")
                sh("echo 'p99 latency 182 ms (budget 200 ms)'")
            }
            stage("security-scan") {
                work("scanning dependency", 25, "0.08")
                sh("echo 'advisory GHSA-xxxx: low severity, ignored' >&2")
            }
            stage("sbom") { work("sbom component", 12, "0.1") }
            stage("coverage") { sh("echo 'coverage: 81.4% of statements'") }
        }
        // the short branch
        sequence {
            stage("lint") { work("lint file", 10, "0.1") }
            stage("docs") { work("rendering page", 6, "0.2") }
        }
    }
    stage("package") { work("adding layer", 8, "0.15") }
    stage("sign") { sh("echo 'signed with key ci-2026'") }
    stage("publish") { work("uploading chunk", 10, "0.15") }
    stage("smoke-test") { work("probe", 5, "0.3") }
    stage("deploy-staging") {
        sh("echo deploying to " + param("target") + "; sleep 1")
        work("rolling out replica", 4, "0.4")
    }
    stage("notify") { sh("echo 'release done, target " + param("target") + "'") }
}
