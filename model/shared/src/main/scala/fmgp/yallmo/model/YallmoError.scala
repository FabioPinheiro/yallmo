package fmgp.yallmo.model

import fmgp.yallmo.tool.FunctionKey

import fmgp.yallmo.orchestration.SessionId
import zio.Duration

/** The complete expected error vocabulary exposed by Yallmo model APIs. */
sealed trait YallmoError extends RuntimeException

object YallmoError {
  final case class UnknownAgent(agentId: AgentId)
      extends RuntimeException(s"No agent is registered with id '${AgentId.value(agentId)}'")
      with YallmoError

  final case class StorageFailed(error: YallmoError)
      extends RuntimeException(s"Storage failed: ${error.getMessage}", error)
      with YallmoError

  final case class InvalidSessionId(value: String, reason: String)
      extends RuntimeException(s"Invalid session ID '$value': $reason")
      with YallmoError

  final case class AgentNotInSession(sessionId: SessionId, agentId: AgentId)
      extends RuntimeException(s"Agent '${AgentId.value(agentId)}' is not associated with session '${sessionId.value}'")
      with YallmoError

  final case class UnknownTool(requestedKey: FunctionKey)
      extends RuntimeException(s"No tool is registered with key '$requestedKey'")
      with YallmoError

  final case class ToolUnavailable(functionKey: FunctionKey, reason: String)
      extends RuntimeException(s"Tool '$functionKey' is unavailable: $reason")
      with YallmoError

  final case class ToolUnavailableToAgent(agentId: AgentId, functionKey: FunctionKey)
      extends RuntimeException(s"Agent '${AgentId.value(agentId)}' is not allowed to call tool '$functionKey'")
      with YallmoError

  final case class UnknownSkill(name: String)
      extends RuntimeException(s"No skill is registered with name '$name'")
      with YallmoError

  final case class UnknownSkillSection(name: String, section: String)
      extends RuntimeException(s"Skill '$name' has no section '$section'")
      with YallmoError

  final case class SkillReadFailed(path: String, message: String, cause: Throwable)
      extends RuntimeException(s"Skill file '$path' could not be read: $message", cause)
      with YallmoError

  final case class SkillTooLarge(maxBytes: Int)
      extends RuntimeException(s"Skill file exceeds its $maxBytes byte size limit")
      with YallmoError

  final case class EmptyActionBatch(agentId: AgentId)
      extends RuntimeException(s"Agent '${AgentId.value(agentId)}' returned an empty action batch")
      with YallmoError

  final case class InvalidMessage(reason: String) extends RuntimeException(reason) with YallmoError

  final case class InvalidAgentDecision(reason: String) extends RuntimeException(reason) with YallmoError

  final case class TurnLimitExceeded(limit: Int)
      extends RuntimeException(s"Agent run exceeded its $limit turn limit")
      with YallmoError

  final case class ActionLimitExceeded(limit: Int)
      extends RuntimeException(s"Agent run exceeded its $limit action limit")
      with YallmoError

  final case class AgentTimedOut(timeout: Duration)
      extends RuntimeException(s"Agent run timed out after $timeout")
      with YallmoError

  final case class InvalidAgentBudget(message: String) extends RuntimeException(message) with YallmoError

  final case class AgentExecutionFailed(agentId: AgentId, message: String, cause: Throwable)
      extends RuntimeException(s"Agent '${AgentId.value(agentId)}' failed: $message", cause)
      with YallmoError

  final case class ToolExecutionFailed(functionKey: FunctionKey, message: String, cause: Throwable)
      extends RuntimeException(s"Tool '$functionKey' failed: $message", cause)
      with YallmoError

  final case class FunctionApprovalDenied(functionKey: FunctionKey, reason: String)
      extends RuntimeException(s"Tool '$functionKey' was not approved: $reason")
      with YallmoError

  final case class InvalidToolArguments(functionKey: FunctionKey, reason: String)
      extends RuntimeException(s"Tool '$functionKey' received invalid arguments: $reason")
      with YallmoError

  final case class SessionAlreadyExists(id: SessionId)
      extends RuntimeException(s"Session '${id.value}' already exists")
      with YallmoError

  final case class SessionNotFound(id: SessionId)
      extends RuntimeException(s"Session '${id.value}' does not exist")
      with YallmoError

  final case class EmptyAgentIds(id: SessionId)
      extends RuntimeException(s"Session '${id.value}' must contain at least one agent ID")
      with YallmoError

  final case class DuplicateAgentId(id: SessionId, agentId: AgentId)
      extends RuntimeException(s"Session '${id.value}' contains agent '${AgentId.value(agentId)}' more than once")
      with YallmoError

  final case class EmptyAppend(id: SessionId)
      extends RuntimeException(s"Cannot append an empty message batch to session '${id.value}'")
      with YallmoError

  /** A retryable compare-and-set rejection; no messages or session state were written. */
  final case class SessionHeadConflict(id: SessionId, expectedHead: Option[MessageId], actualHead: Option[MessageId])
      extends RuntimeException(s"Session '${id.value}' head changed from $expectedHead to $actualHead")
      with YallmoError

  /** A stale info/archive revision; the session was not modified. Independent of message-head conflicts. */
  final case class SessionMetadataConflict(id: SessionId, expectedRevision: Long, actualRevision: Long)
      extends RuntimeException(
        s"Session '${id.value}' metadata revision changed from $expectedRevision to $actualRevision"
      )
      with YallmoError

  final case class InvalidSessionInfo(id: SessionId, reason: String)
      extends RuntimeException(s"Invalid info for session '${id.value}': $reason")
      with YallmoError

  final case class StorageFailure(message: String, cause: Throwable)
      extends RuntimeException(message, cause)
      with YallmoError

  final case class BlobUploadFailed(reason: BlobUploadFailure) extends RuntimeException(reason.message) with YallmoError

  final case class BlobMissing(blobId: BlobId)
      extends RuntimeException(s"Blob '${blobId.value}' is missing")
      with YallmoError
  final case class BlobAlreadyExists(blobId: BlobId)
      extends RuntimeException(s"Blob '${blobId.value}' already exists")
      with YallmoError
  final case class BlobWriterClosed(blobId: BlobId)
      extends RuntimeException(s"Blob writer '${blobId.value}' is closed")
      with YallmoError

  case object AudioStreamBusy extends RuntimeException("Audio engine is busy") with YallmoError
  final case class AudioStreamTimedOut(stage: String)
      extends RuntimeException(s"Audio stream timed out during $stage")
      with YallmoError
  final case class AudioStreamFailed(message: String) extends RuntimeException(message) with YallmoError

  final case class InvalidConfig(message: String) extends RuntimeException(message) with YallmoError
  final case class AuthenticationFailure(message: String) extends RuntimeException(message) with YallmoError
  final case class HttpFailure(message: String) extends RuntimeException(message) with YallmoError

  /** Provider quota/billing exhaustion is distinct from temporary throttling; neither implies an automatic retry. */
  final case class ProviderQuotaExceeded(provider: String)
      extends RuntimeException(s"$provider quota or billing limit reached (HTTP 429)")
      with YallmoError
  final case class ProviderRateLimited(provider: String)
      extends RuntimeException(s"$provider temporarily rate limited the request (HTTP 429)")
      with YallmoError
  final case class ProviderTooManyRequests(provider: String)
      extends RuntimeException(s"$provider returned HTTP 429 (unclassified limit)")
      with YallmoError
  final case class ProviderTimedOut(provider: String)
      extends RuntimeException(s"$provider request timed out")
      with YallmoError
  final case class ProtocolFailure(message: String) extends RuntimeException(message) with YallmoError
  final case class EmptyResponse(message: String) extends RuntimeException(message) with YallmoError
  final case class LlmUnknownTool(name: FunctionKey)
      extends RuntimeException(s"OpenAI Codex requested unknown tool '$name'")
      with YallmoError
  final case class ToolExecutionFailure(name: FunctionKey, cause: Throwable)
      extends RuntimeException(s"Tool '$name' failed: ${cause.getMessage}", cause)
      with YallmoError
  final case class ToolLoopLimitExceeded(limit: Int)
      extends RuntimeException(s"LLM tool loop exceeded max iterations: $limit")
      with YallmoError

  final case class Unexpected(cause: Throwable)
      extends RuntimeException(Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName), cause)
      with YallmoError

  def fromThrowable(error: Throwable): YallmoError = error match
    case known: YallmoError => known
    case other              => Unexpected(other)
}
