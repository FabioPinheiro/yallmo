package fmgp.yallmo.agents

import fmgp.yallmo.model.{AgentId, StreamingAudioAgent, YallmoError}
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.StreamingTranscriberConfig
import zio.stream.ZStream

/** A transcription program over a streaming-audio provider. It owns request defaults and recording-retention policy; it
  * never creates a chat message, stores audio inside the provider, or retries/replays microphone input.
  */
final class StreamingTranscriberAgent(
    val id: AgentId,
    provider: LlmProviderAudioStreaming,
    settings: StreamingTranscriberConfig
) extends StreamingAudioAgent[Any] {
  override val defaultLanguage = settings.language
  override val persistAudio = settings.persistAudio

  override def transcribe(
      audio: ZStream[Any, YallmoError, AudioChunk],
      language: Option[AudioLanguage]
  ): ZStream[Any, YallmoError, AudioStreamEvent] =
    provider.inferenceWithAudioStream(AudioStreamConfig(language.getOrElse(defaultLanguage)), audio)
}
