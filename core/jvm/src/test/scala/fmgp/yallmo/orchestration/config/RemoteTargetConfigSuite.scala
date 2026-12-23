package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.MachineId
import munit.FunSuite
import zio.json.*

import java.nio.file.Path

final class RemoteTargetConfigSuite extends FunSuite {
  private val target = RemoteTargetConfig(
    host = "example.invalid",
    user = "fixture",
    directory = "/srv/project",
    privateKey = Some("/temporary/key"),
    knownHosts = Some("/temporary/known_hosts")
  )
  private val fingerprint = "SHA256:w+RUg/QJFranEFijXJA/3LtXO0YB3p6VxhMd+1jwYBQ"
  private val agentTarget = RemoteTargetConfig(
    host = "example.invalid",
    user = "fixture",
    directory = "/srv/project",
    sshAgent = Some(RemoteTargetConfig.AgentEnvironment),
    hostKeyFingerprint = Some(fingerprint)
  )

  test("remotes are inert named config data with port 22 by default and no implicit selection") {
    val yaml = """remotes:
  example:
    host: example.invalid
    user: fixture
    privateKey: /temporary/key
    knownHosts: /temporary/known_hosts
    directory: /srv/project
"""
    val config = ConfigDocument.parse(Path.of("isolated.yaml"), yaml, Map.empty).toOption.get.config
    assertEquals(config.remotes, Map(MachineId("example") -> target))
    assert(config.agents.isEmpty)
    assertEquals(config.toJson.fromJson[Config], Right(config))
    assertEquals("{}".fromJson[Config].toOption.get.remotes, Map.empty[MachineId, RemoteTargetConfig])
    assertEquals(target.toString, "RemoteTargetConfig(<redacted>)")
    assertEquals(agentTarget.toString, "RemoteTargetConfig(<redacted>)")
  }

  test("a remote can authenticate through an SSH agent and pin one host-key fingerprint") {
    val yaml = s"""remotes:
  rpi:
    host: example.invalid
    user: fixture
    sshAgent: ${RemoteTargetConfig.AgentEnvironment}
    hostKeyFingerprint: $fingerprint
    directory: /srv/project
"""
    val config = ConfigDocument.parse(Path.of("isolated.yaml"), yaml, Map.empty).toOption.get.config
    assertEquals(config.remotes, Map(MachineId("rpi") -> agentTarget))
    assertEquals(agentTarget.toJson.fromJson[RemoteTargetConfig], Right(agentTarget))
    assert(ConfigFile.validate(Config(remotes = Map(MachineId("rpi") -> agentTarget))).isRight)
    val socketTarget = agentTarget.copy(sshAgent = Some("/run/ssh-agent.sock"))
    assertEquals(socketTarget.toJson.fromJson[RemoteTargetConfig], Right(socketTarget))
    assert(ConfigFile.validate(Config(remotes = Map(MachineId("rpi") -> socketTarget))).isRight)
  }

  test("target validation rejects relative directories, invalid ports and incomplete credentials") {
    val invalid = List(
      target.copy(host = ""),
      target.copy(user = "\nfixture"),
      target.copy(privateKey = Some(" ")),
      target.copy(privateKey = None),
      target.copy(sshAgent = Some(RemoteTargetConfig.AgentEnvironment)),
      target.copy(knownHosts = Some("")),
      target.copy(knownHosts = None),
      agentTarget.copy(privateKey = Some("/temporary/key")),
      agentTarget.copy(sshAgent = Some("relative/agent.sock")),
      agentTarget.copy(sshAgent = Some("/run/ssh-agent.sock\n")),
      agentTarget.copy(sshAgent = Some("")),
      agentTarget.copy(sshAgent = None),
      agentTarget.copy(knownHosts = Some("/temporary/known_hosts")),
      agentTarget.copy(hostKeyFingerprint = Some("MD5:aa:bb")),
      agentTarget.copy(hostKeyFingerprint = Some("SHA256:short")),
      agentTarget.copy(hostKeyFingerprint = Some("SHA256:w+RUg/QJFranEFijXJA/3LtXO0YB3p6VxhMd+1jwYBQ=")),
      agentTarget.copy(hostKeyFingerprint = None),
      target.copy(port = 0),
      target.copy(port = 65536),
      target.copy(directory = "relative"),
      target.copy(directory = "/multiline\nworkspace"),
      target.copy(directory = "/contains\u0000nul")
    )
    invalid.foreach { value =>
      assert(!value.isValid)
      val error = ConfigFile.validate(Config(remotes = Map(MachineId("example") -> value))).swap.toOption.get
      assert(!error.getMessage.contains("/temporary"))
    }
    assert(
      ConfigFile
        .validate(Config(remotes = Map(MachineId("example") -> target.copy(directory = "/with 'quotes'"))))
        .isRight
    )
  }

  test("remote IDs reserve colon but host addresses and directories do not") {
    val ipv6 = target.copy(host = "::1", directory = "/srv/a:b")
    val valid = Config(remotes = Map(MachineId("buildbox") -> ipv6))
    assertEquals(valid.toJson.fromJson[Config], Right(valid))
    for id <- List("build:box", " bad ", "", "x" * 129, "line\nbreak") do {
      val invalid = s"""{"remotes":{${id.toJson}:${ipv6.toJson}}}"""
      assert(invalid.fromJson[Config].isLeft)
      assert(ConfigDocument.parse(Path.of("isolated.json"), invalid, Map.empty).isLeft)
    }
  }

  test("unknown target fields and embedded credentials are not accepted") {
    val json = target.toJson.dropRight(1) + ",\"password\":\"not-supported\"}"
    assert(json.fromJson[RemoteTargetConfig].isLeft)
  }
}
