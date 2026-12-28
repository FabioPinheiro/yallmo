package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, LlmStopReason}
import fmgp.yallmo.tts.{AudioClip, SpeechSegment, TtsError}
import zio.*

/** Reads only the latest text message; earlier conversation history is never sent to speech synthesis. Direct
  * invocation remains restricted to literal User text, independently of ephemeral Read selections.
  */
final class TtsAgent(val id: AgentId, synthesize: SpeechSegment => IO[TtsError, AudioClip])
    extends Agent[Any]
    with AgentInvocation[Any] {
  def agentId: AgentId = id

  def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
    for {
      text <- request.input.lastOption match {
        case Some(MessagePayload.User(text))         => ZIO.succeed(text)
        case Some(MessagePayload.Assistant(text, _)) => ZIO.succeed(text)
        case _                                       =>
          ZIO.fail(YallmoError.InvalidMessage("TtsAgent requires the last message to be User or Assistant text"))
      }
      output <- speak(text)
    } yield AgentTurnResponse(Chunk(output.payload), LlmStopReason.Stop, blobs = output.blobs)

  private[orchestration] def invoke(input: MessagePayload): IO[YallmoError, InvocationOutput] = input match {
    case MessagePayload.User(text) => speak(text)
    case _                         => ZIO.fail(YallmoError.InvalidMessage("TtsAgent accepts only User text"))
  }

  private def speak(text: String): IO[YallmoError, InvocationOutput] =
    for {
      clip <- synthesize(SpeechSegment(text))
        .mapError(error => YallmoError.AgentExecutionFailed(id, "Speech failed", error))
      blob = Blob(BlobId.fresh(), clip.bytes)
    } yield InvocationOutput(MessagePayload.AudioAttachment(blob.id, AudioFormat.Wav), blobs = Chunk(blob))
}
