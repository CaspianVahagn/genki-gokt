import genki.sentinel.*
import genki.sentinel.runs.InputDto
import genki.sentinel.runs.RunDto
import gokotlin.GoTags
import gokotlin.concurrent.seconds
import gokotlin.http.client
import gokotlin.http.httpStatus
import gokotlin.http.postJson
import gokotlin.json.decodeJson

// The body Slack-style webhooks take.
@GoTags("json")
data class WebhookMessage(val text: String = "")

// "repo 3 #12 Succeeded (4s)". RunDto has the repo id but not its name; a plugin has no repo lookup, so the message shows the id.
fun runMessage(run: RunDto): String {
    val seconds = if (run.finishedAt > 0 && run.startedAt > 0) (run.finishedAt - run.startedAt) / 1000 else 0L
    return "repo " + run.repoId.toString() + " #" + run.number.toString() + " " + run.status + " (" + seconds.toString() + "s)"
}

fun inputMessage(i: InputDto): String = "run " + i.runId.toString() + " is waiting for approval: " + i.prompt

// Posts a message to a webhook on run.finished (and on input.requested unless notifyInput is "false"). The URL is a global secret named
// by config "urlSecret"; it is read on each event (audited as plugin:webhook) and never logged. One attempt per event, 5 s timeout.
class WebhookNotifier : EventListener {
    override val name = "webhook"

    private var ctx: PluginContext? = null

    // The timeout covers the whole exchange, body included.
    private val http = client { timeout = 5.seconds }

    override fun init(ctx: PluginContext) {
        if ((ctx.config["urlSecret"] ?: "") == "") throw IllegalStateException("webhook: config urlSecret (the name of the secret that holds the URL) is not set")
        this.ctx = ctx
    }

    override fun onEvent(e: SentinelEvent) {
        val c = ctx!!
        var text = ""
        if (e.type == "run.finished") {
            val run = RunDto()
            e.payloadJson.decodeJson(run)
            text = runMessage(run)
        } else if (e.type == "input.requested" && (c.config["notifyInput"] ?: "true") != "false") {
            val input = InputDto()
            e.payloadJson.decodeJson(input)
            text = inputMessage(input)
        }
        if (text == "") return
        val url = c.vault.secret(c.config["urlSecret"]!!)
        if (url == null) {
            c.log.warn("the secret " + c.config["urlSecret"] + " is not set (or not global); no message sent")
            return
        }
        post(c, url, text)
    }

    // The error text of a failed request can name the URL (the Go client quotes it): log the status or a fixed text only.
    // url is absolute, so the client (no baseUrl) takes it as it is.
    private fun post(c: PluginContext, url: String, text: String) {
        try {
            http.postJson(url, WebhookMessage(text))
        } catch (e: GoError) {
            val status = e.httpStatus
            if (status != null) c.log.warn("webhook answered HTTP " + status.toString())
            else c.log.warn("the webhook request failed (the error is not logged, it may quote the URL)")
        } catch (e: Exception) {
            c.log.warn("the webhook request failed (the error is not logged, it may quote the URL)")
        }
    }
}
