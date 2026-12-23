package genki.dsl

import genki.protocol.Message

// Phase 2 boundary. The engine talks only to a Host: LocalHost (bare / local mode) or SocketHost (managed mode, P1-02).
// Spec: docs/spec/03-run-protocol.md (Request / response), docs/spec/02-pipeline-dsl.md (Stage states).

// Stage states (spec 02 "Stage states"). Wire form: wireStageStatus.
enum class StageStatus { Pending, Running, WaitingInput, Succeeded, Failed, Skipped, Cancelled }

// Result of a run (spec 03 run.end). Wire form: wireRunStatus.
enum class RunStatus { Succeeded, Failed, Cancelled }

// Lower-case strings on the wire (spec 03 stage.end / run.end).
fun wireStageStatus(s: StageStatus): String = when (s) {
    StageStatus.Pending -> "pending"
    StageStatus.Running -> "running"
    StageStatus.WaitingInput -> "waiting_input"
    StageStatus.Succeeded -> "succeeded"
    StageStatus.Failed -> "failed"
    StageStatus.Skipped -> "skipped"
    StageStatus.Cancelled -> "cancelled"
}

fun wireRunStatus(s: RunStatus): String = when (s) {
    RunStatus.Succeeded -> "succeeded"
    RunStatus.Failed -> "failed"
    RunStatus.Cancelled -> "cancelled"
}

// A request the host answered with ok=false (denied, not found, rejected input). The DSL call throws it, so the stage fails.
class GenkiRequestError(message: String) : Exception(message)

// Invalid pipeline definition or invalid run options. Raised before any event is emitted.
class PipelineException(message: String) : Exception(message)

interface Host {
    // Receives every event of the run, in order per stage.
    fun emit(m: Message)

    // Synchronous request; returns the value or throws GenkiRequestError.
    fun request(kind: String, name: String, args: Map<String, String>): String

    // Registers a secret value so that the host never prints or forwards it.
    fun addMask(value: String)
}

// Options of one run (CLI agent flags, docs/spec/02-pipeline-dsl.md#agent-cli-contract).
class RunOptions(
    val workspace: String = "",
    val params: Map<String, String> = mapOf(),
    val only: String? = null,
    val from: String? = null,
    val noDocker: Boolean = false,
    val runId: String = "local",
)
