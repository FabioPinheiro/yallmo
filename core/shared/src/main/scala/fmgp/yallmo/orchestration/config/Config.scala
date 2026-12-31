package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.{AgentId, MachineId, User, UserId}
import zio.json.*

/** Immutable configuration data. Decoding, copying and serialization never initialize runtime resources.
  *
  * AgentCatalog owns agent/provider construction, caches and concurrency for a chosen configuration snapshot. Catalogs
  * use IDs as JSON object keys; provider definitions do not repeat those IDs. JSON serialization includes configured
  * credentials; never log the serialized configuration.
  *
  * @param browserAudioPort
  *   browser microphone/TTS HTTP port (1–65535); missing fields in older files default to 5180
  * @param tts
  *   local voices in display order. The first is the backend default; users may select an initial voice via defaultTTS.
  */
final case class Config(
    agents: Map[AgentId, AgentConfig] = Map.empty,
    providers: Map[ProviderId, ProviderConfig] = Map.empty,
    browserAudioPort: Int = 5180,
    users: Map[UserId, User] = Map.empty,
    skillSearch: Config.SkillSearchSettings = Config.SkillSearchSettings(),
    remotes: Map[MachineId, RemoteTargetConfig] = Map.empty,
    tts: List[Config.Tts] = Nil,
    bloodcode: Option[Config.BloodCodeSettings] = None
)

object Config {

  /** Trusted absolute path to the isolation launcher. No executor is looked up on PATH. */
  @jsonNoExtraFields
  final case class BloodCodeSettings(executable: String) derives JsonCodec

  /** Voice IDs are scoped to the selected speech provider. */
  @jsonNoExtraFields
  final case class Tts(providerId: ProviderId, voice: String) derives JsonCodec

  /** Explicitly provision matching pinned model/vocabulary files. Strings remain portable configuration data. Resident
    * indexes are an application-local bounded LRU; eviction retires the index (GC reclaims its vectors).
    */
  @jsonNoExtraFields
  final case class SkillSearchSettings(
      enabled: Boolean = false,
      modelPath: Option[String] = None,
      vocabularyPath: Option[String] = None,
      maxTokens: Int = 256,
      inferenceParallelism: Int = 1,
      maxCorpusCharacters: Int = 2000000,
      maxChunks: Int = 10000,
      maxResidentIndexes: Int = 8,
      chunkCharacters: Int = 900,
      overlapCharacters: Int = 120,
      embeddingBatchSize: Int = 16,
      minScore: Double = 0.2,
      initializationTimeoutSeconds: Int = 120,
      queryTimeoutSeconds: Int = 30
  ) derives JsonCodec {
    def validate: Either[fmgp.yallmo.model.YallmoError, Unit] =
      Either.cond(
        (!enabled || (modelPath.exists(_.trim.nonEmpty) && vocabularyPath.exists(_.trim.nonEmpty))) &&
          maxTokens >= 3 && maxTokens <= 8192 && inferenceParallelism >= 1 && inferenceParallelism <= 32 &&
          maxCorpusCharacters > 0 && maxChunks > 0 && maxResidentIndexes > 0 &&
          chunkCharacters > 0 && overlapCharacters >= 0 && overlapCharacters < chunkCharacters &&
          embeddingBatchSize > 0 && minScore.isFinite && minScore >= -1 && minScore <= 1 &&
          initializationTimeoutSeconds > 0 && queryTimeoutSeconds > 0,
        (),
        fmgp.yallmo.model.YallmoError.InvalidConfig(
          "Invalid skillSearch settings: provision model/vocabulary when enabled and use positive bounded budgets, valid overlap and finite cosine threshold"
        )
      )
  }

  @jsonNoExtraFields
  private final case class Credential(
      secretHash: String,
      defaultAgentId: Option[AgentId] = None,
      admin: Boolean = false,
      enableGitCommit: Boolean = false,
      @jsonAliases("defualtTTS") defaultTTS: Option[User.DefaultTTS] = None
  ) derives JsonCodec

  given JsonCodec[Config] = {
    // Only config users omit id: the mapping key is the login identity, not a duplicate credential field.
    val usersCodec = summon[JsonCodec[Map[UserId, Credential]]].transform[Map[UserId, User]](
      _.map { case (id, credential) =>
        id -> User(
          id,
          credential.secretHash,
          credential.defaultAgentId,
          credential.admin,
          credential.enableGitCommit,
          credential.defaultTTS
        )
      },
      _.map { case (name, user) =>
        name -> Credential(user.secretHash, user.defaultAgentId, user.admin, user.enableGitCommit, user.defaultTTS)
      }
    )
    given JsonDecoder[Map[UserId, User]] = usersCodec.decoder
    given JsonEncoder[Map[UserId, User]] = usersCodec.encoder
    DeriveJsonCodec.gen[Config]
  }
}
