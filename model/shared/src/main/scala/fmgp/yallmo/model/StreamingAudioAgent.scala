package fmgp.yallmo.model

import fmgp.yallmo.model.llm.*
import zio.{IO, ZIO}
import zio.stream.ZStream

/** An agent whose program consumes live PCM and produces transient transcription events, not chat turns. Recording
  * transport/storage ownership stays with the caller; defaults and retention policy belong to the agent.
  */
trait StreamingAudioAgent[-Environment] extends Agent[Environment] {
  def defaultLanguage: AudioLanguage
  def persistAudio: Boolean

  /** Missing language uses this agent's default. Normal input completion means Finish; interruption means Cancel. */
  def transcribe(
      audio: ZStream[Any, YallmoError, AudioChunk],
      language: Option[AudioLanguage] = None
  ): ZStream[Environment, YallmoError, AudioStreamEvent]

  override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
    ZIO.fail(
      YallmoError.InvalidConfig("Streaming transcription requires audio.start, not a chat turn or agents.invoke")
    )
}
