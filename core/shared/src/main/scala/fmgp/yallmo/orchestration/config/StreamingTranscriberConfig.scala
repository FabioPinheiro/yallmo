package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.model.llm.AudioLanguage
import zio.json.*

/** Workflow settings stored under agents.<id>.config, never on the provider connection or config root. */
@jsonNoExtraFields
final case class StreamingTranscriberConfig(
    language: AudioLanguage = AudioLanguage.English,
    persistAudio: Boolean = false
) derives JsonCodec

object StreamingTranscriberConfig {
  val AgentType = "StreamingTranscriberAgent"

  private def invalid =
    YallmoError.InvalidConfig("Streaming transcriber config requires valid language and persistAudio settings")

  def decode(definition: AgentConfig): Either[YallmoError, StreamingTranscriberConfig] =
    for {
      _ <- Either.cond(!definition.config.fields.exists(_._2 == zio.json.ast.Json.Null), (), invalid)
      settings <- definition.config.toJson.fromJson[StreamingTranscriberConfig].left.map(_ => invalid)
    } yield settings

  /** Pure structural validation; never constructs a provider or probes engine readiness. */
  def validate(config: Config): Either[YallmoError, Unit] =
    config.agents.values.filter(_.agentType == AgentType).foldLeft[Either[YallmoError, Unit]](Right(())) {
      (result, definition) =>
        for {
          _ <- result
          _ <- decode(definition)
          _ <- Either.cond(
            definition.providerIds.toList match {
              case id :: Nil => config.providers.get(id).exists(_.isInstanceOf[ProviderConfig.SherpaOnnx])
              case _         => false
            },
            (),
            YallmoError.InvalidConfig("StreamingTranscriberAgent requires exactly one streaming-audio provider")
          )
        } yield ()
    }
}
