package fmgp.yallmo.model

import munit.FunSuite
import zio.Chunk
import zio.json.{DecoderOps, EncoderOps}

import java.time.Instant

final class MessageSuite extends FunSuite {
  private val timestamp = Instant.parse("2026-01-01T00:00:00Z")
  private val data = MessageData(AgentId("human"), None, timestamp, Message.User("héllo 🌍"))
  private val message = Message(data)
  private val dataJson =
    """{"agentId":"human","timestamp":"2026-01-01T00:00:00Z","payload":{"User":{"text":"héllo 🌍"}}}"""
  private val expectedId = "sha256:cbcecc2b605fad64ba60f50e4b0e0bf1953d32543978e720a8cdbd236b4c0b44"
  private val messageJson = s"""{"id":"$expectedId","data":$dataJson}"""

  test("inference survives Message and MessageMaybe JSON without changing hashes, data or parent links") {
    val inference = InferenceMetadata(
      TurnId.fresh,
      ExecutionId.fresh,
      Some(fmgp.yallmo.orchestration.config.ProviderId.unsafe("local")),
      "test-model",
      Some(ModelUsage(Some(24576L), Some(12288L), Some(500L)))
    )
    val accounted = message.copy(inference = Some(inference))
    assertEquals(accounted.id, message.id)
    assertEquals(accounted.data.toJson, dataJson)
    assertEquals(accounted.toJson.fromJson[Message], Right(accounted))
    val maybe: MessageMaybe = accounted
    assertEquals(maybe.toJson, accounted.toJson)
    assertEquals(maybe.toJson.fromJson[MessageMaybe], Right(maybe))
    assertEquals(messageJson.fromJson[Message].map(_.inference), Right(None))
    assertEquals(
      ModelUsage(inputTokens = Some(0L)).toJson.fromJson[ModelUsage],
      Right(ModelUsage(inputTokens = Some(0L)))
    )
  }

  test("legacy assistant JSON and SHA-256 are exact; a supplied phase is part of the addressed payload") {
    val legacy = Message(data.copy(payload = Message.Assistant("answer")))
    val json = """{"agentId":"human","timestamp":"2026-01-01T00:00:00Z","payload":{"Assistant":{"text":"answer"}}}"""
    val id = "sha256:fbbf8b6d1ff8909a142d5da1bc0ea27482ccb1e205b7c840f97fdc9f28109e88"
    assertEquals(legacy.data.toJson, json)
    assertEquals(MessageId.value(legacy.id), id)
    assertEquals(legacy.toJson, s"""{"id":"$id","data":$json}""")
    assertEquals(legacy.toJson.fromJson[Message], Right(legacy))
    AssistantPhase.values.foreach { phase =>
      val phased = Message(data.copy(payload = Message.Assistant("answer", Some(phase))))
      val maybe: MessageMaybe = phased
      assertNotEquals(phased.id, legacy.id)
      assertEquals(phased.toJson.fromJson[Message], Right(phased))
      assertEquals(maybe.toJson.fromJson[MessageMaybe], Right(maybe))
      assert(phased.toJson.replace(MessageId.value(phased.id), id).fromJson[Message].isLeft)
    }
  }

  test("message preserves the id/data wire shape and UTF-8 content address across platforms") {
    assertEquals(data.toJson, dataJson)
    assertEquals(MessageId.value(message.id), expectedId)
    assertEquals(message.id, MessageId.from(data))
    assertEquals(message.toJson, messageJson)
    assertEquals(messageJson.fromJson[Message], Right(message))
  }

  test("MessageMaybe preserves the full Message envelope and hash validation") {
    val value: MessageMaybe = message
    assertEquals(value.toJson, messageJson)
    assertEquals(messageJson.fromJson[MessageMaybe], Right(value))
    val reversed = s"""{"data":$dataJson,"id":"$expectedId"}"""
    assertEquals(reversed.fromJson[MessageMaybe], Right(value))
    val forged = messageJson.replace(expectedId, MessageId.value(MessageId.sha256("wrong")))
    assert(forged.fromJson[MessageMaybe].isLeft)
  }

  test("MessageMaybe encodes a missing message as an id-only object without an ADT tag") {
    val missing: MessageMaybe = MessageMissing(message.id)
    val json = s"""{"id":"$expectedId"}"""
    assertEquals(missing.toJson, json)
    assertEquals(json.fromJson[MessageMaybe], Right(missing))
    assertEquals(MessageMissing(message.id).toJson, json)
    assert(json.fromJson[Message].isLeft)
  }

  test("MessageMaybe round-trips mixed complete and missing messages") {
    val values: Chunk[MessageMaybe] = Chunk(message, MessageMissing(MessageId.sha256("unavailable")))
    assertEquals(values.toJson.fromJson[Chunk[MessageMaybe]], Right(values))
  }

  test("MessageMaybe never falls back to missing when data is present but invalid") {
    val invalidData = Seq(
      "null",
      "{}",
      "42",
      "[]",
      """"not message data"""",
      """{"agentId":"human","payload":{"User":{"text":"hello"}}}"""
    )
    invalidData.foreach { data =>
      val json = s"""{"id":"$expectedId","data":$data}"""
      assert(json.fromJson[MessageMaybe].isLeft, clues(json))
    }
  }

  test("MessageMaybe requires a valid id and an object envelope even when data is absent") {
    Seq(
      "{}",
      """{"id":null}""",
      """{"id":"not-an-id"}""",
      """{"data":null}""",
      "null",
      "[]",
      "42",
      s""""$expectedId""""
    ).foreach(json => assert(json.fromJson[MessageMaybe].isLeft, clues(json)))
  }

  private val audio = MessagePayload.AudioAttachment(
    BlobId.from("00000000-0000-0000-0000-000000000001").toOption.get,
    AudioFormat.Wav,
    Some("recording")
  )
  private val payloads: Seq[MessagePayload] = Seq(Message.User("hello"), Message.Assistant("answer"), audio)

  payloads.foreach { payload =>
    Seq(None, Some(message.id)).foreach { parentId =>
      test(s"${payload.getClass.getSimpleName} message round-trips with parent $parentId") {
        val value = Message(data.copy(parentId = parentId, payload = payload))
        assertEquals(value.toJson.fromJson[Message], Right(value))
        assertEquals(value.data.toJson.fromJson[MessageData], Right(value.data))
        assertEquals(value.id, MessageId.from(value.data))
      }
    }
  }

  test("an omitted or null optional parent decodes to the same canonical message") {
    val explicitNull = messageJson.replace("\"timestamp\"", "\"parentId\":null,\"timestamp\"")
    assertEquals(messageJson.fromJson[Message], Right(message))
    assertEquals(explicitNull.fromJson[Message], Right(message))
    assertEquals(explicitNull.fromJson[Message].map(_.toJson), Right(messageJson))
    assert(!messageJson.contains("parentId"))
  }

  private val alterations = Seq(
    "payload text" -> data.copy(payload = Message.User("private altered text")),
    "payload type" -> data.copy(payload = Message.Assistant("héllo 🌍")),
    "author" -> data.copy(agentId = AgentId("other")),
    "parent" -> data.copy(parentId = Some(message.id)),
    "timestamp" -> data.copy(timestamp = timestamp.plusSeconds(1))
  )

  alterations.foreach { case (field, altered) =>
    test(s"decoding rejects altered $field with a constant safe error") {
      val json = s"""{"id":"$expectedId","data":${altered.toJson}}"""
      assertEquals(json.fromJson[Message], Left("(message id does not match data)"))
    }
  }

  test("decoding rejects removing or replacing a parent without recomputing the id") {
    val original = Message(data.copy(parentId = Some(message.id)))
    val replacement = MessageId.sha256("different parent")
    Seq(None, Some(replacement)).foreach { parentId =>
      val json = s"""{"id":"${MessageId.value(original.id)}","data":${data.copy(parentId = parentId).toJson}}"""
      assertEquals(json.fromJson[Message], Left("(message id does not match data)"))
    }
  }

  test("decoding rejects a well-formed but wrong id") {
    val json = messageJson.replace(expectedId, MessageId.value(MessageId.sha256("wrong id")))
    assertEquals(json.fromJson[Message], Left("(message id does not match data)"))
  }

  test("decoding validates the format of message and parent ids with the existing codec") {
    val malformedIds = Seq("", "not-an-id", expectedId.toUpperCase, expectedId.dropRight(1), s"${expectedId}0")
    malformedIds.foreach { id =>
      val malformedMessage = s"""{"id":"$id","data":$dataJson}"""
      val malformedParent = messageJson.replace("\"timestamp\"", s""""parentId":"$id","timestamp"""")
      Seq(malformedMessage, malformedParent).foreach { json =>
        val result = json.fromJson[Message]
        assert(result.isLeft)
        assert(result.swap.toOption.get.contains("artifact id must be sha256:"))
      }
    }
  }

  test("decoding rejects missing required envelope and data fields") {
    val fields = Seq(
      """"agentId":"human"""",
      """"timestamp":"2026-01-01T00:00:00Z"""",
      """"payload":{"User":{"text":"héllo 🌍"}}"""
    )
    val missingDataFields = fields.indices.map { index =>
      val incompleteData = fields.patch(index, Nil, 1).mkString("{", ",", "}")
      s"""{"id":"$expectedId","data":$incompleteData}"""
    }
    val missingEnvelopeFields = Seq(s"""{"data":$dataJson}""", s"""{"id":"$expectedId"}""")
    (missingEnvelopeFields ++ missingDataFields).foreach { json =>
      assert(json.fromJson[Message].isLeft, clues(json))
    }
  }
}
