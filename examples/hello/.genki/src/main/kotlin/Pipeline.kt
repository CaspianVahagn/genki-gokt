import genki.dsl.*

// The hello pipeline (P1-03): test -> [lint, build]. The sources are the sample repo one level up (the workspace).
fun main() = pipeline("hello") {
    stage("test") {
        // DEMO_TOKEN comes from <workspace>/.genki/secrets.local.env; its value is masked in every log line.
        val token = secret("DEMO_TOKEN")
        docker("alpine:3") {
            env("DEMO_TOKEN", token)
            sh("sh test/hello_test.sh")
            sh("echo \"token is \$DEMO_TOKEN\"")
        }
    }
    parallel {
        stage("lint") {
            docker("alpine:3") { sh("sh -n hello.sh && sh -n test/hello_test.sh") }
        }
        stage("build") {
            docker("alpine:3") {
                sh("mkdir -p build && cp hello.sh build/hello.sh")
            }
            archive("build/hello.sh")
        }
    }
}
