package fmgp.yallmo.orchestration.config

import munit.FunSuite
import zio.json.*

final class SkillSearchSettingsSuite extends FunSuite {
  test("omitted search is disabled; configuration codecs only carry portable immutable data") {
    val default = "{}".fromJson[Config].toOption.get
    assertEquals(default.skillSearch, Config.SkillSearchSettings())
    assertEquals(default.skillSearch.validate, Right(()))
    val enabled = Config(skillSearch =
      Config.SkillSearchSettings(
        enabled = true,
        modelPath = Some("/not/opened/model"),
        vocabularyPath = Some("/not/opened/vocab")
      )
    )
    assertEquals(enabled.toJson.fromJson[Config], Right(enabled))
    assertEquals(enabled.skillSearch.validate, Right(()))
  }

  test("invalid host budgets are rejected before resource acquisition") {
    val base = Config.SkillSearchSettings()
    for invalid <- List(
        base.copy(enabled = true),
        base.copy(maxTokens = 2),
        base.copy(inferenceParallelism = 0),
        base.copy(maxCorpusCharacters = 0),
        base.copy(maxChunks = 0),
        base.copy(maxResidentIndexes = 0),
        base.copy(chunkCharacters = 0),
        base.copy(overlapCharacters = 900),
        base.copy(embeddingBatchSize = 0),
        base.copy(minScore = Double.NaN),
        base.copy(minScore = 1.1),
        base.copy(initializationTimeoutSeconds = 0),
        base.copy(queryTimeoutSeconds = 0)
      )
    do assert(invalid.validate.isLeft)
  }
}
