package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, LlmStopReason}
import fmgp.yallmo.tts.{AudioClip, SpeechSegment, TtsError}
import munit.ZSuite
import zio.*

final class TtsAgentSuite extends ZSuite {
  private val id = AgentId("narrator")
  private val clip = AudioClip(Chunk[Byte](1, 2, 3), 24000)

  for latest <- List(MessagePayload.User("Read only this. Second sentence."), MessagePayload.Assistant("Latest reply."))
  do
    testZ(s"turn speaks only the last ${latest.getClass.getSimpleName} message") {
      for {
        calls <- Ref.make(Vector.empty[SpeechSegment])
        agent = new TtsAgent(id, segment => calls.update(_ :+ segment).as(clip))
        response <- agent.turn(
          AgentTurnRequest(
            model = "",
            input = Seq(
              MessagePayload.Instructions("Do not read these instructions"),
              MessagePayload.User("Old user text"),
              MessagePayload.Assistant("Old assistant text"),
              MessagePayload.AudioAttachment(BlobId.fresh(), AudioFormat.Wav),
              latest
            )
          )
        )
        sent <- calls.get
      } yield {
        assertEquals(sent, Vector(SpeechSegment(latest.contentStr)))
        assertEquals(response.stopReason, LlmStopReason.Stop)
        assertEquals(response.blobs.size, 1)
        assertEquals(response.blobs.head.bytes, clip.bytes)
        assertEquals(response.output, Chunk(MessagePayload.AudioAttachment(response.blobs.head.id, AudioFormat.Wav)))
      }
    }

  testZ("missing or non-text latest input is rejected without falling back to older User text") {
    for {
      calls <- Ref.make(0)
      agent = new TtsAgent(id, _ => calls.update(_ + 1).as(clip))
      results <- ZIO.foreach(
        List(
          Seq.empty[MessagePayload],
          Seq(MessagePayload.User("Do not read me"), MessagePayload.AudioAttachment(BlobId.fresh(), AudioFormat.Wav)),
          Seq(MessagePayload.User("Do not read me"), MessagePayload.Context("context", "not a chat message"))
        )
      )(input => agent.turn(AgentTurnRequest(model = "", input = input)).either)
      count <- calls.get
    } yield {
      assert(results.forall(_.left.exists(_.isInstanceOf[YallmoError.InvalidMessage])))
      assertEquals(count, 0)
    }
  }

  testZ("synthesis failure remains a typed agent execution failure") {
    val agent = new TtsAgent(id, _ => ZIO.fail(TtsError.Unavailable))
    agent.turn(AgentTurnRequest(model = "", input = Seq(MessagePayload.User("hello")))).either.map { result =>
      assert(result.left.exists(_.isInstanceOf[YallmoError.AgentExecutionFailed]))
    }
  }

  testZ("direct invocation still accepts only literal User text") {
    val agent = new TtsAgent(id, _ => ZIO.succeed(clip))
    for {
      output <- agent.invoke(MessagePayload.User("hello"))
      rejected <- agent.invoke(MessagePayload.Assistant("not User")).either
    } yield {
      assertEquals(output.blobs.map(_.bytes), Chunk(clip.bytes))
      assert(rejected.isLeft)
    }
  }
}
