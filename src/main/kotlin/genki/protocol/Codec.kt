package genki.protocol

import gokotlin.GoTags
import go.encoding.json.*
import go.time.now
import gokotlin.json.toJson
import gokotlin.json.decodeJson

// Malformed line, unknown or missing type.
class ProtocolException(message: String) : Exception(message)

@GoTags("json")
data class Envelope(val v: Int = 0, val type: String = "", val ts: Long = 0)

// One NDJSON line (no trailing newline): {"v":1,"type":"...","ts":<unixMillis>,<fields>}
fun encode(m: Message, ts: Long = now().unixMilli()): String {
    val body = m.toJson()
    // body is always a non-empty JSON object "{...}" (every message has fields); splice the envelope in front.
    // GK-016: @GoEmbedded works (v0.4.0-alpha), but here it would need a mutable `env` on all 13 messages, set before marshal (a race
    // when one message is written twice concurrently), and the envelope keys would come last. The splice keeps messages immutable.
    return "{\"v\":" + PROTOCOL_VERSION + ",\"type\":\"" + m.type + "\",\"ts\":" + ts + "," + body.substring(1)
}


fun decodeEnvelope(line: String): Envelope {
    val env = Envelope()

    try {
        line.decodeJson(env)
    } catch (e: Exception) {
        throw ProtocolException("invalid JSON: " + e.message)
    }
    return env
}

fun decode(line: String): Message {
    val env = decodeEnvelope(line)
    if (env.type == "") throw ProtocolException("missing type")
    val bytes = line.toByteArray()
    val msg: Message = when (env.type) {
        "hello" -> Hello()
        "welcome" -> Welcome()
        "reject" -> Reject()
        "stage.start" -> StageStart()
        "stage.end" -> StageEnd()
        "step.start" -> StepStart()
        "step.end" -> StepEnd()
        "log" -> Log()
        "artifact" -> ArtifactMsg()
        "request" -> Request()
        "response" -> Response()
        "cancel" -> Cancel()
        "run.end" -> RunEnd()
        else -> throw ProtocolException("unknown type: " + env.type)
    }
    try {
        bytes.decodeJson(msg)
    } catch (e: Exception) {
        throw ProtocolException("invalid " + env.type + ": " + e.message)
    }
    return msg
}
