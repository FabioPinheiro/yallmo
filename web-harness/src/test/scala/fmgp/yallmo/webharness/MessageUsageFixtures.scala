package fmgp.yallmo.webharness

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{ProviderContinuation, ProviderId}
import fmgp.yallmo.orchestration.{EventMessage, Session, SessionId}
import fmgp.yallmo.server.protocol.YallmoProtocol.{MessageSnapshot, SessionSnapshot}
import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionKey, SkillLoaded}
import java.time.Instant

private[webharness] object MessageUsageFixtures {
  val usage = ModelUsage(
    inputTokens = Some(24576L),
    cachedInputTokens = Some(12288L),
    outputTokens = Some(500L),
    cacheWriteTokens = Some(100L),
    cacheWrite30mTokens = Some(60L),
    cacheWrite12hTokens = Some(40L),
    reasoningOutputTokens = Some(120L),
    reportedTotalTokens = Some(25076L)
  )
  val inference = InferenceMetadata(
    TurnId.fresh,
    ExecutionId.fresh,
    Some(fmgp.yallmo.orchestration.config.ProviderId.unsafe("configured-local")),
    "fixture-model",
    Some(usage)
  )
  private val callId = FunctionCallId.unsafe("usage-tool")
  private val payloads = List(
    Message.User("hello"),
    MessagePayload.Reasoning(
      Some("public summary"),
      ProviderContinuation(ProviderId.unsafe("dialect"), None, "PRIVATE_CONTINUATION_RAW_PROMPT_CREDENTIAL")
    ),
    Message.Assistant("answer"),
    Message.ToolCall(FunctionCall(callId, FunctionKey.scalamode, "{}", workspace = WorkspaceContext.Here)),
    Message.ToolOutput(SkillLoaded(callId, Map.empty)),
    Message.Assistant("partial measurement")
  )
  val messages: List[Message] = payloads.zipWithIndex.foldLeft(List.empty[Message]) {
    case (previous, (payload, index)) =>
      val metadata = index match {
        case 1 => Some(inference)
        case 3 => Some(inference.copy(turnId = TurnId.fresh, usage = None))
        case 5 =>
          Some(
            inference.copy(
              turnId = TurnId.fresh,
              usage = Some(ModelUsage(cachedInputTokens = Some(0L), outputTokens = Some(0L)))
            )
          )
        case _ => None
      }
      previous :+ Message(
        MessageData(AgentId("author"), previous.lastOption.map(_.id), Instant.EPOCH.plusSeconds(index.toLong), payload)
      ).copy(inference = metadata)
  }
  val session = Session(SessionId.unsafe("message-usage"), List(AgentId("author")), messages)
  val history = SessionSnapshot.from(session)
  val headers = messages.map(message => MessageSnapshot.from(EventMessage.from(message)))
}
