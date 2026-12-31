package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import fmgp.yallmo.tool.{
  AppliedEdit,
  FunctionCall,
  FunctionCallId,
  FunctionKey,
  FunctionToolDefinition,
  ScalaModeResult,
  ToolDefinition
}

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.skill.{Skill, SkillContent, SkillRef}
import zio.*
import fmgp.yallmo.model.{MessagePayload}
import fmgp.yallmo.model.*
// /** Re-export the model-layer identifier used by agents throughout orchestration. */
// type AgentId = fmgp.yallmo.model.AgentId

// object AgentId {
//   def from(value: String): Either[String, AgentId] = fmgp.yallmo.model.AgentId.from(value)

//   def unsafe(value: String): AgentId = fmgp.yallmo.model.AgentId.unsafe(value)

//   def value(id: AgentId): String = fmgp.yallmo.model.AgentId.value(id)
// }

// extension (id: AgentId) {
//   def value: String = AgentId.value(id)
// }

/** The explicit request handled by an [[AgentInstance]]. */
final case class AgentTask(prompt: String)

/** The terminal answer produced by an agent run. */
final case class AgentResult(
    agentId: AgentId,
    text: String
)

/** One completed turn's generated messages, in output order, and its next execution decision.
  *
  * Native output order and provider identifiers are retained: text, reasoning and calls may interleave. Calls already
  * present in output must match the decision exactly; decision-only agents instead let the runner materialize their
  * calls after output. Inference belongs to the first generated message, once. No empty assistant is needed for
  * call-only output. Generated blobs are validated and saved before any referencing output is published.
  */
final case class AgentTurn(
    output: Seq[MessagePayload],
    decision: AgentDecision,
    inference: Option[InferenceMetadata] = None,
    blobs: Chunk[Blob] = Chunk.empty
) {

  /** Compatibility view for text-only callers, never used to reconstruct the transcript. */
  def assistant: Option[MessagePayload.Assistant] = output.collectFirst { case text: MessagePayload.Assistant => text }

  /** Validate native call/action correspondence before persistence or execution. Only decision-only calls are appended.
    * Provider item IDs remain on original output calls; executable actions correlate by call ID, name and arguments.
    */
  def messagesWithCalls(calls: Chunk[FunctionCall]): Either[YallmoError, Seq[MessagePayload]] = {
    val outputCalls = output.collect { case MessagePayload.ToolCall(call) => call }
    val validIds = calls.forall(_.id.value.trim.nonEmpty) && calls.map(_.id).distinct.size == calls.size
    // Native proposals have no authority over routing. Retain provider IDs and ordering, but stamp the runner's location.
    val matching =
      outputCalls.size == calls.size && outputCalls.iterator.zip(calls.iterator).forall { case (native, prepared) =>
        native.id == prepared.id && native.name == prepared.name && native.argumentsJson == prepared.argumentsJson &&
        (native.workspace == WorkspaceContext.Here || native.workspace == prepared.workspace)
      }
    if blobs.map(_.id).distinct.size != blobs.size || !blobs.forall(blob => output.exists(_.blobIds.contains(blob.id)))
    then Left(YallmoError.InvalidAgentDecision("Unreferenced or duplicate generated blobs"))
    else if output.exists {
        case _: MessagePayload.Workspace | _: MessagePayload.Directive | _: MessagePayload.ToolOutput => true
        case _                                                                                        => false
      }
    then
      Left(
        YallmoError.InvalidAgentDecision(
          "Agent output cannot manufacture workspace changes, directives or tool results"
        )
      )
    else if !validIds then Left(YallmoError.InvalidAgentDecision("Function call IDs must be non-blank and unique"))
    else if outputCalls.nonEmpty && !matching then
      Left(YallmoError.InvalidAgentDecision("Output function calls must match executable actions in order"))
    else if outputCalls.nonEmpty then {
      val locations = calls.map(call => call.id -> call.workspace).toMap
      Right(output.map {
        case MessagePayload.ToolCall(call) => MessagePayload.ToolCall(call.copy(workspace = locations(call.id)))
        case other                         => other
      })
    } else Right(output ++ calls.map(MessagePayload.ToolCall.apply))
  }
}

object AgentTurn {

  /** Source compatibility for decision agents. The ordered output is the only stored representation. */
  def apply(assistant: Option[MessagePayload.Assistant], decision: AgentDecision): AgentTurn =
    new AgentTurn(assistant.toSeq, decision)

  def apply(
      assistant: Option[MessagePayload.Assistant],
      decision: AgentDecision,
      additionalMessages: Seq[MessagePayload]
  ): AgentTurn = new AgentTurn(assistant.toSeq ++ additionalMessages, decision)
}

/** Compatibility output containing the terminal answer and a payload snapshot. Never reapplied to managed history. */
final case class AgentTurnResult(
    result: AgentResult,
    runContext: RunContext
)

/** A provider-neutral external-tool invocation proposed by an agent.
  *
  * Native calls retain their provider ID. If `callId` is absent, the runner assigns one before recording and executing
  * the invocation; tools and approval checks always receive the resolved ID.
  */
final case class ExternalFunctionCall(
    functionKey: FunctionKey,
    argumentsJson: String,
    callId: Option[FunctionCallId] = None
)

/** Typed results returned by host tools, separate from provider-visible text. */
sealed trait ExternalFunctionResult {
  def text: String
}

object ExternalFunctionResult {

  /** Only a successful authorized selection control may return this value. The runner persists its event with the
    * result.
    */
  final case class WorkspaceChanged(text: String, workspace: WorkspaceContext) extends ExternalFunctionResult

  final case class Generic(
      override val text: String
  ) extends ExternalFunctionResult

  final case class FileEdited(path: String, edits: Vector[AppliedEdit]) extends ExternalFunctionResult {
    override def text: String = fmgp.yallmo.tool.FileEdited.summary(edits.size)
  }

  /** Successful skill reads retain their references until the runner attaches the recorded call ID. */
  final case class SkillsLoaded(skills: Map[SkillRef, SkillContent]) extends ExternalFunctionResult {
    override def text: String = fmgp.yallmo.tool.SkillLoaded.renderForLlm(skills)
  }

  /** Host timings in milliseconds, with the same phase boundaries as [[fmgp.yallmo.tool.ScalaModeOutput]]. */
  final case class ScalaMode(
      result: ScalaModeResult,
      logs: Seq[String] = Seq.empty,
      exitCode: Int = 0,
      truncated: Boolean = false,
      compilationTime: Long = 0L,
      executionTime: Long = 0L,
      totalTime: Long = 0L,
      executionSetupTime: Option[Long] = None,
      executionEnvironment: Option[ScalaExecutionEnvironment] = None
  ) extends ExternalFunctionResult {
    def output: String = result.output // FIXME REMOVE?
    override def text: String = output
  }

  /** Browser build bytes travel only through the trusted publication path, never in the persisted tool payload. */
  final case class BloodCode(
      text: String,
      artifact: Option[fmgp.yallmo.tool.WasmArtifact],
      blobs: Chunk[fmgp.yallmo.model.Blob]
  ) extends ExternalFunctionResult

  def apply(text: String): ExternalFunctionResult = Generic(text)
}

/** Static configuration explicitly available to one agent for an entire run.
  *
  * The runner never replaces this value after a run starts. Tools must be advertised here before the runner can resolve
  * a model-requested capability.
  *
  * TODO FIXME use Seq Instead of Chunk
  */
final case class StaticContext[+R](
    systemPrompt: String,
    functions: Chunk[FunctionToolDefinition] = Chunk.empty,
    skills: Chunk[Skill] = Chunk.empty,
    tools: Chunk[ToolDefinition] = Chunk.empty
)

/** A model-proposed action. Its execution remains owned by the trusted [[AgentRunner]]. */
enum LlmAction {
  case CallExternalFunction(call: ExternalFunctionCall)
}

/** One outcome of an [[AgentInstance]] turn.
  *
  * A batch permits independent tool calls in one model turn. The runner executes the batch in declaration order today;
  * concurrent execution must be introduced only for explicitly safe capabilities.
  */
enum AgentDecision {
  case FinalAnswer(text: String)
  case Actions(actions: Chunk[LlmAction])
}

/** Global guardrails for one orchestration run. */
final case class AgentBudget(
    maxTurns: Int,
    maxActions: Int,
    timeout: Duration
) {
  def validate: Either[YallmoError.InvalidAgentBudget, Unit] =
    if maxTurns <= 0 then Left(YallmoError.InvalidAgentBudget("maxTurns must be positive"))
    else if maxActions <= 0 then Left(YallmoError.InvalidAgentBudget("maxActions must be positive"))
    else if timeout <= Duration.Zero then Left(YallmoError.InvalidAgentBudget("timeout must be positive"))
    else Right(())
}

object AgentBudget {
  val default: AgentBudget = AgentBudget(maxTurns = 128, maxActions = 256, timeout = 10.minutes)
}
