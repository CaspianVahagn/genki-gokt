package genki.protocol

import gokotlin.GoTags

// Wire protocol between an Agent and its host. Spec: docs/spec/03-run-protocol.md
const val PROTOCOL_VERSION = 1

// `type` is a computed property (no backing field), so it is not a JSON field; the codec adds v/type/ts (Codec.kt).
// All constructor parameters have defaults so the codec can create an empty instance to unmarshal into.
sealed interface Message {
    val type: String
}

@GoTags("json")
data class StageNode(val name: String = "", val children: List<StageNode> = listOf(), val parallel: Boolean = false)

// What `agent --describe` prints (spec 02/03): the root StageNode plus the names of the params the pipeline declares. params == null: an agent
// that predates the field (the declared params are unknown); an empty list: it declares none. A StageNode reads the same JSON (extra field ignored).
// GK-095 (positive): `List<String>?` is a Go `[]string`, nil for null and absent, so the nullable list is a usable absent / empty / filled tri-state.
@GoTags("json")
data class AgentGraph(
    val name: String = "",
    val children: List<StageNode> = listOf(),
    val parallel: Boolean = false,
    val params: List<String>? = null,
)

// Host-side only, never on the wire (an agent does not send it): what the RunView needs of a run of a Sentinel besides stage events, from the
// snapshot and run.updated / run.finished frames of the WebSocket source (spec 09, RunView header). status is the API status ("Queued", "Preparing", ...).
// Times are unix ms, 0 = not yet. ref / commitSha / params feed the replay line.
@GoTags("json")
data class RunMeta(
    val status: String = "",
    val error: String = "",
    val agentBuildId: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    val ref: String = "",
    val commitSha: String = "",
    val params: Map<String, String> = mapOf(),
) : Message {
    override val type: String get() = "run.meta"
}

// Agent -> Host

@GoTags("json")
data class Hello(
    val protocol: Int = PROTOCOL_VERSION,
    val pipeline: String = "",
    val agentVersion: String = "",
    val graph: StageNode = StageNode(),
) : Message {
    override val type: String get() = "hello"
}

@GoTags("json")
data class StageStart(val stage: String = "") : Message {
    override val type: String get() = "stage.start"
}

@GoTags("json")
data class StageEnd(val stage: String = "", val status: String = "", val durationMs: Long = 0) : Message {
    override val type: String get() = "stage.end"
}

@GoTags("json")
data class StepStart(val stage: String = "", val step: Int = 0, val cmd: String = "") : Message {
    override val type: String get() = "step.start"
}

@GoTags("json")
data class StepEnd(val stage: String = "", val step: Int = 0, val exitCode: Int = 0) : Message {
    override val type: String get() = "step.end"
}

@GoTags("json")
data class Log(val stage: String = "", val stream: String = "", val line: String = "", val cont: Boolean = false) : Message {
    override val type: String get() = "log"
}

@GoTags("json")
data class ArtifactMsg(val path: String = "", val size: Long = 0, val sha256: String = "") : Message {
    override val type: String get() = "artifact"
}

@GoTags("json")
data class Request(
    val id: Long = 0,
    val kind: String = "",
    val name: String = "",
    val args: Map<String, String> = mapOf(),
) : Message {
    override val type: String get() = "request"
}

@GoTags("json")
data class RunEnd(val status: String = "") : Message {
    override val type: String get() = "run.end"
}

// Host -> Agent

@GoTags("json")
data class Welcome(
    val runId: String = "",
    val params: Map<String, String> = mapOf(),
    val workspace: String = "",
    val maskList: List<String> = listOf(),
) : Message {
    override val type: String get() = "welcome"
}

@GoTags("json")
data class Reject(val reason: String = "") : Message {
    override val type: String get() = "reject"
}

@GoTags("json")
data class Response(val id: Long = 0, val ok: Boolean = false, val value: String = "", val error: String = "") : Message {
    override val type: String get() = "response"
}

@GoTags("json")
data class Cancel(val reason: String = "") : Message {
    override val type: String get() = "cancel"
}
