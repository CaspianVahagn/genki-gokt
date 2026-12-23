import genki.sentinel.sentinel

// A custom Sentinel (spec 10 "Embedding"): the stock `genki sentinel serve` plus two plugins.
// `mysentinel serve --addr 127.0.0.1:9400` is `genki sentinel serve` with them installed.
fun main(args: Array<String>) {
    sentinel(args.toList()) {
        config {
            maxConcurrentRuns = 4
        }
        // urlSecret: the name of a global secret that holds the webhook URL (set it with `genki secret set`).
        // GENKI_PLUGIN_WEBHOOK_URLSECRET overrides it, GENKI_PLUGIN_WEBHOOK_NOTIFYINPUT=false turns the approval message off.
        install(WebhookNotifier(), config = mapOf("urlSecret" to "SLACK_WEBHOOK_URL", "notifyInput" to "true"))
        install(DeployPlugin())
    }
}
