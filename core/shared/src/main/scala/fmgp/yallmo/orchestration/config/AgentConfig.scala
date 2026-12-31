package fmgp.yallmo.orchestration.config

import fmgp.yallmo.tool.bloodcode.BloodExecutionTarget
import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment
import zio.json.*
import zio.json.ast.Json

/** Definition of one agent.
  *
  * Native adapters require exactly one matching provider. EchoAgent needs neither a provider nor a filesystem. Model,
  * prompt and generation options remain part of the native caller's request; ConfiguredAgentSettings decodes reusable
  * native settings. Runtime adapters also enforce the tool allowlist on fully assembled requests, independently of
  * context construction.
  *
  * @param providerIds
  *   providers available to the program; empty is structurally valid, but current native adapters require exactly one.
  *   At the config boundary, singular `providerId` normalizes to one entry; supplying both spellings is rejected
  * @param config
  *   native model/systemPrompt/guidelines/thinkingLevel/parallelToolCalls settings used during request assembly
  * @param capabilities
  *   omitted fields inherit the application's available context; explicit empty allowlists disable capabilities
  * @param budget
  *   per-run turn/action limits and timeout; omitted fields retain application defaults
  * @param filesystem
  *   optional trusted root configuration; decoding does not open or grant a filesystem capability
  * @param bloodcodeExecution
  *   optional BloodCode target; omission disables BloodCode even when the host executable is available
  */
final case class AgentConfig(
    agentType: String,
    providerIds: Seq[ProviderId] = Seq.empty,
    config: Json.Obj = Json.Obj(),
    capabilities: AgentCapabilities = AgentCapabilities(),
    filesystem: Option[FileSystemConfig] = None,
    scalamodeExecution: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm,
    budget: AgentBudgetConfig = AgentBudgetConfig(),
    bloodcodeExecution: Option[BloodExecutionTarget] = None
)
object AgentConfig {
  private val derived = DeriveJsonCodec.gen[AgentConfig]
  given JsonCodec[AgentConfig] = JsonCodec(
    derived.encoder,
    JsonDecoder[Json].mapOrFail {
      case value: Json.Obj if value.fields.exists { case (key, field) =>
            key == "scalamodeExecution" && field == Json.Null
          } =>
        Left("scalamodeExecution must be jvm, js-node or jvm-unrestricted when supplied")
      case value: Json.Obj if value.fields.exists { case (key, field) => key == "budget" && field == Json.Null } =>
        Left("Agent budget must be an object when supplied")
      case value: Json.Obj if value.fields.exists(_._1 == "providerId") =>
        if value.fields.exists(_._1 == "providerIds") then Left("Use providerId or providerIds, not both")
        else
          value.fields.collectFirst { case ("providerId", id: Json.Str) => id } match {
            case Some(id) =>
              derived.decoder.fromJsonAST(
                Json.Obj(
                  value.fields.filterNot(_._1 == "providerId") :+
                    ("providerIds" -> Json.Arr(id))
                )
              )
            case None => Left("providerId must be a string")
          }
      case value => derived.decoder.fromJsonAST(value)
    }
  )
}

/** Trusted root for an agent's filesystem. Relative roots use the process working directory, not the config file's
  * directory. Loading this data neither checks that the directory exists nor creates it. Runtime setup resolves root
  * symlinks to an existing absolute path before opening the filesystem; links within that workspace remain forbidden.
  */
final case class FileSystemConfig(root: String) derives JsonCodec
