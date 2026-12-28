package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.{AgentCapabilities, HasAgentCapabilities}
import zio.*

/** The registry boundary cannot trust callers to have assembled requests through a native program. */
private[orchestration] class ConfiguredAgent(
    delegate: Agent[Any],
    val capabilities: AgentCapabilities
) extends Agent[Any]
    with HasAgentCapabilities {
  override def toolWirings(tools: Seq[AgentTool[RunContext]]): IO[YallmoError, Seq[AgentTool[RunContext]]] =
    delegate.toolWirings(tools)
  override val id: AgentId = delegate.id

  override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] = {
    val filtered = capabilities.filterRequest(request)
    delegate.turn(filtered).flatMap { response =>
      val forbidden = response.output.exists {
        case MessagePayload.ToolCall(call) =>
          (capabilities.tools.isDefined || capabilities.functions.isDefined) && !filtered.tools.exists(
            _.name == call.name
          )
        case _ => false
      }
      if forbidden then
        InferenceMetadata.logUnstored(response.inference) *> ZIO.fail(
          YallmoError.InvalidConfig(
            s"Agent '${AgentId.value(id)}' returned a tool call forbidden by its configured capability policy"
          )
        )
      else ZIO.succeed(response)
    }
  }
}

private[orchestration] object ConfiguredAgent {
  def apply(delegate: Agent[Any], capabilities: AgentCapabilities): Agent[Any] =
    if capabilities == AgentCapabilities() then delegate
    else
      delegate match {
        case value: StreamingAudioAgent[?] =>
          val streaming = value.asInstanceOf[StreamingAudioAgent[Any]]
          new ConfiguredAgent(delegate, capabilities) with StreamingAudioAgent[Any] {
            override val defaultLanguage = streaming.defaultLanguage
            override val persistAudio = streaming.persistAudio
            override def transcribe(
                audio: zio.stream.ZStream[Any, YallmoError, AudioChunk],
                language: Option[AudioLanguage]
            ): zio.stream.ZStream[Any, YallmoError, AudioStreamEvent] = streaming.transcribe(audio, language)
          }
        case value: AgentInvocation[?] =>
          val invocation = value.asInstanceOf[AgentInvocation[Any]]
          new ConfiguredAgent(delegate, capabilities) with AgentInvocation[Any] {
            def agentId: AgentId = delegate.id
            private[orchestration] def invoke(input: MessagePayload): IO[YallmoError, InvocationOutput] =
              invocation.invoke(input)
          }
        case _: AudioAgent[?] => new ConfiguredAgent(delegate, capabilities) with AudioAgent[Any]
        case _                => new ConfiguredAgent(delegate, capabilities)
      }
}
