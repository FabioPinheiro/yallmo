package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import zio.json.*

/** A persisted speech-output agent has exactly one local provider and a literal voice selection. */
final case class TtsAgentConfig(voice: String) derives JsonDecoder

object TtsAgentConfig {
  val AgentType = "TtsAgent"

  def decode(definition: AgentConfig): Either[YallmoError, TtsAgentConfig] =
    definition.config
      .as[TtsAgentConfig]
      .left
      .map(_ => YallmoError.InvalidConfig("TtsAgent requires config.voice"))
      .flatMap(settings =>
        Either
          .cond(settings.voice.trim.nonEmpty, settings, YallmoError.InvalidConfig("TtsAgent voice must not be blank"))
      )

  def validate(config: Config): Either[YallmoError, Unit] =
    config.agents.values.filter(_.agentType == AgentType).foldLeft[Either[YallmoError, Unit]](Right(())) {
      (result, definition) =>
        for {
          _ <- result
          _ <- decode(definition)
          _ <- Either.cond(
            definition.providerIds.toList match {
              case id :: Nil => config.providers.get(id).exists(_.isInstanceOf[ProviderConfig.LocalTts])
              case _         => false
            },
            (),
            YallmoError.InvalidConfig("TtsAgent requires exactly one LocalTts provider")
          )
        } yield ()
    }
}
