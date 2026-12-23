package genki.sentinel.runs

import genki.protocol.StageNode
import genki.sentinel.store.InputRequest
import genki.sentinel.store.Run
import genki.sentinel.store.StageRun
import gokotlin.GoTags
import gokotlin.json.toJson
import gokotlin.json.decodeJson

// The payloads of the run events and the REST run bodies. Spec: docs/spec/08-api-realtime.md ("Event payloads").
// Times are unix milliseconds, 0 = not yet.
@GoTags("json")
data class RunDto(
    val id: Long = 0,
    val repoId: Long = 0,
    val number: Long = 0,
    val status: String = "",
    val ref: String = "",
    val commitSha: String = "",
    val params: Map<String, String> = mapOf(),
    val error: String = "",
    val agentBuildId: Long? = null,
    val startedBy: Long? = null,
    val rerunOf: Long? = null,
    val triggerId: Long? = null,
    val queuedAt: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    // "plugin:<kind>" when a plugin TriggerSource started the run, else "" (poll and cron runs show their triggerId).
    val triggerKind: String = "",
)

@GoTags("json")
data class StageDto(
    val name: String = "",
    val parentPath: String = "",
    val ord: Long = 0,
    val status: String = "",
    val lineCount: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
)

// An input request: the payload of input.requested / input.answered and an element of RunSnapshot.inputs. status: open | approved | rejected | timeout | cancelled.
@GoTags("json")
data class InputDto(
    val id: Long = 0,
    val runId: Long = 0,
    val stage: String = "",
    val prompt: String = "",
    val status: String = "",
    val answeredBy: Long? = null,
    val answeredAt: Long = 0,
)

// The reply to `subscribe run:<id>`, and the body of GET /repos/:id/runs/:n. inputs: the requests still open.
@GoTags("json")
data class RunSnapshot(
    val run: RunDto = RunDto(),
    val stages: List<StageDto> = listOf(),
    val graph: StageNode = StageNode(),
    val inputs: List<InputDto> = listOf(),
)

@GoTags("json")
data class StageUpdated(val runId: Long = 0, val stage: StageDto = StageDto())

@GoTags("json")
data class LogLine(val n: Long = 0, val ts: Long = 0, val s: String = "", val l: String = "")

@GoTags("json")
data class LogBatch(val runId: Long = 0, val stage: String = "", val lines: List<LogLine> = listOf())

// GET .../stages/:name/log
@GoTags("json")
data class LogPage(val stage: String = "", val lines: List<LogLine> = listOf())

// Where the run machinery publishes. The WebSocket Hub implements it (genki.sentinel.api imports this package, not the other way round:
// Go has no import cycles). payloadJson must be a valid JSON value.
interface EventSink {
    fun publish(topic: String, type: String, payloadJson: String)

    // A log.batch: the Hub keeps the structure so a client that is still backfilling gets the batch trimmed (spec 08).
    fun publishLog(topic: String, batch: LogBatch)
}

fun encodeJson(v: Any?): String = v.toJson()

// params_json -> map. A value that is not a flat string map reads as no params.
fun decodeParams(json: String): Map<String, String> {
    return try {
        json.decodeJson<Map<String, String>>()
    } catch (e: Exception) {
        mapOf()
    }
}

fun encodeParams(params: Map<String, String>): String = encodeJson(params)

fun toRunDto(r: Run): RunDto = RunDto(
    r.id, r.repoId, r.number, r.status, r.ref, r.commitSha, decodeParams(r.paramsJson), r.error,
    r.agentBuildId, r.startedBy, r.rerunOf, r.triggerId, r.queuedAt, r.startedAt, r.finishedAt, r.triggerKind,
)

fun toStageDto(s: StageRun): StageDto = StageDto(s.name, s.parentPath, s.ord, s.status, s.lineCount, s.startedAt, s.finishedAt)

fun toInputDto(i: InputRequest): InputDto = InputDto(i.id, i.runId, i.stage, i.prompt, i.status, i.answeredBy, i.answeredAt)

fun runTopic(runId: Long): String = "run:" + runId.toString()

fun repoTopic(repoId: Long): String = "repo:" + repoId.toString()

fun logTopic(runId: Long, stage: String): String = "run:" + runId.toString() + ":log:" + stage
