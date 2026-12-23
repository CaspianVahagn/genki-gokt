package genki.sentinel.api

import gokotlin.GoTags
import gokotlin.json.toJson

// WebSocket frames. Spec: docs/spec/08-api-realtime.md ("WebSocket session").
// Client -> server frames are decoded from one envelope {"type": ..., "topic": ..., "fromLine": ...} (fromLine: log topics only, -1 = absent); unknown fields are ignored.
// Server -> client frames are encoded here, except published events which are spliced in by Hub.publish (the payload is raw JSON).

@GoTags("json")
data class ClientFrame(val type: String = "", val topic: String = "", val fromLine: Long = -1)

@GoTags("json")
data class HelloFrame(val type: String = "hello", val user: String = "", val serverVersion: String = "")

@GoTags("json")
data class PongFrame(val type: String = "pong")

@GoTags("json")
data class ErrorFrame(val type: String = "error", val topic: String = "", val code: Int = 0)

// Encodes one frame (a @GoTags("json") value) as a JSON string.
fun encodeFrame(v: Any?): String = v.toJson()

// A JSON string literal for s (quotes and escapes included).
fun jsonString(s: String): String = encodeFrame(s)
