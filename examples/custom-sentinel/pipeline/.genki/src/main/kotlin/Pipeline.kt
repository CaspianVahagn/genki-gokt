import genki.dsl.*

// Waits for an approval, then calls the `deploy` action of the custom Sentinel (DeployPlugin).
// On a stock Sentinel the action fails with "unknown action".
fun main() = pipeline("deploy-demo") {
    stage("deploy") {
        input("deploy?")
        val result = action("deploy", mapOf("env" to "prod"))
        sh("echo " + result)
    }
}
