package fmgp.yallmo.model.llm

import fmgp.yallmo.model.{ClientCapabilities, ExecutionId, InferenceMetadata, MessagePayload, TurnId}
import munit.FunSuite
import zio.json.*

final class AgentTurnRequestSuite extends FunSuite {
  private def request = AgentTurnRequest("test-model", Seq(MessagePayload.Instructions("System")))

  test("new requests have fresh turn identities; copies and validation preserve identity") {
    val first = request
    val second = request
    assertNotEquals(first.turnId, second.turnId)
    assertEquals(first.copy(model = "another-model").turnId, first.turnId)
    assertEquals(first.validate.map(_.turnId), Right(first.turnId))
    assertEquals(first.turnId.toJson.fromJson[TurnId], Right(first.turnId))
  }

  test("callers can supply a turn identity independently of execution identity") {
    val id = TurnId.fresh
    val execution = ExecutionId.fresh
    val first = request.copy(turnId = id, executionId = Some(execution))
    val next = request.copy(executionId = Some(execution))
    assertEquals(first.turnId, id)
    assertNotEquals(next.turnId, id)
    assertEquals(first.executionId, next.executionId)
  }

  test("final model input keeps only the latest rendering directive when built from raw history") {
    val plain = ClientCapabilities(false, false, false, false, false, false, false)
    val previous = MessagePayload.Directive.fromClientCapabilities(plain)
    val latest = MessagePayload.Directive.fromClientCapabilities(plain.copy(mermaid = true))
    val general = MessagePayload.Directive("Keep unrelated guidance")
    val past = MessagePayload.User("Past request")
    val current = MessagePayload.User("Current request")
    val instructions = MessagePayload.Instructions("System")
    val rebuilt = request.copy(input = Seq(previous, past, general, latest, current, instructions))

    assertEquals(rebuilt.modelInput, Seq(past, general, latest, current, instructions))
    assertEquals(rebuilt.input.head, previous)
  }

  test("inference round-trips with turnId and rejects metadata without it") {
    val inference = InferenceMetadata(TurnId.fresh, ExecutionId.fresh, None, "test-model", None)
    val json = inference.toJson
    assert(json.contains("\"turnId\":"))
    assert(!json.contains("\"requestId\":"))
    assertEquals(json.fromJson[InferenceMetadata], Right(inference))
    assert(json.replace("\"turnId\":", "\"requestId\":").fromJson[InferenceMetadata].isLeft)
    assert("""{"model":"test-model","executionId":"execution"}""".fromJson[InferenceMetadata].isLeft)
  }
}
