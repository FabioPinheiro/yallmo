package fmgp.yallmo.server.application

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.{BlobOps, BlobUploader}
import fmgp.yallmo.agents.StreamingTranscriberAgent
import fmgp.yallmo.orchestration.config.StreamingTranscriberConfig
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.util.Base64
import munit.FunSuite
import zio.*
import zio.stream.ZStream

final class LiveAudioServiceSuite extends FunSuite {
  private def resolve(provider: LlmProviderAudioStreaming, retain: Boolean)(
      id: AgentId
  ): IO[YallmoError, StreamingAudioAgent[Any]] =
    if id == AgentId("test-streaming") then
      ZIO.succeed(new StreamingTranscriberAgent(id, provider, StreamingTranscriberConfig(persistAudio = retain)))
    else ZIO.fail(YallmoError.UnknownAgent(id))

  private def run[E, A](effect: ZIO[Scope, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(ZIO.scoped(effect)).getOrThrowFiberFailure() }
  private val segment = AudioSegmentId.fresh()
  private val pcm = Chunk[Byte](0, 0, 1, 0)
  private val encoded = Base64.getEncoder.encodeToString(pcm.toArray)
  private val provider = new LlmProviderAudioStreaming {
    def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
      ZStream.succeed(AudioStreamEvent.Started("test")) ++
        audio.map(_ => AudioStreamEvent.TextPartial(segment, "provisional")) ++
        ZStream(AudioStreamEvent.TextFinal(segment, "completed text"), AudioStreamEvent.Completed)
  }
  private def fixture(
      retain: Boolean,
      storageFails: Boolean = false,
      recognition: LlmProviderAudioStreaming = provider
  ) = for {
    saved <- Ref.make(Option.empty[Chunk[Byte]])
    blobs = new BlobOps {
      def readBlob(id: BlobId, timeout: Duration): IO[YallmoError, Blob] = ZIO.fail(YallmoError.BlobMissing(id))
      def beginBlobUpload(id: BlobId, total: Long): IO[YallmoError, BlobUploader] =
        if storageFails then ZIO.fail(YallmoError.AudioStreamFailed("private storage detail"))
        else
          Ref.make(Chunk.empty[Byte]).map { bytes =>
            new BlobUploader {
              def blobId = id
              def append(offset: Long, chunk: Chunk[Byte]) = bytes.updateAndGet(_ ++ chunk).map(_.size.toLong)
              def complete = bytes.get.flatMap(data => saved.set(Some(data))).as(id)
              def abort = ZIO.unit
            }
          }
    }
    service <- LiveAudioService.make(resolve(recognition, retain), blobs)
    connection <- service.open
  } yield (connection, service, saved)

  test("language defaults and retention are isolated per selected transcription agent") {
    run(for {
      languages <- Ref.make(Vector.empty[AudioLanguage])
      recognition = new LlmProviderAudioStreaming {
        def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
          ZStream.succeed(AudioStreamEvent.Started("test")) ++
            ZStream.fromZIO(languages.update(_ :+ config.language)).drain ++ audio.drain ++
            ZStream.succeed(AudioStreamEvent.Completed)
      }
      first = new StreamingTranscriberAgent(
        AgentId("ephemeral"),
        recognition,
        StreamingTranscriberConfig(AudioLanguage.English, false)
      )
      second = new StreamingTranscriberAgent(
        AgentId("retained"),
        recognition,
        StreamingTranscriberConfig(AudioLanguage.PortuguesePortugal, true)
      )
      agents = Map(first.id -> first, second.id -> second)
      blobs <- fmgp.yallmo.orchestration.storage.StorageInMemory.make
      service <- LiveAudioService.make(
        id => ZIO.fromOption(agents.get(id)).orElseFail(YallmoError.UnknownAgent(id)),
        blobs
      )
      outcomes <- ZIO.foreach(List(first.id, second.id)) { id =>
        for {
          connection <- service.open
          started <- connection.start(AudioStart.Params(id, "per-agent"))
          _ <- connection.finish(AudioFinish.Params(started.recordingId, -1))
          terminal <- connection.take.repeatUntil(_.update.isInstanceOf[AudioUpdate.Completed])
          _ <- connection.close
        } yield terminal.update
      }
      seen <- languages.get
    } yield {
      assertEquals(seen, Vector(AudioLanguage.English, AudioLanguage.PortuguesePortugal))
      assertEquals(outcomes.head, AudioUpdate.Completed("", AudioStorageResult.NotRequested))
      outcomes.last match {
        case AudioUpdate.Completed("", _: AudioStorageResult.Saved) => ()
        case other                                                  => fail(other.toString)
      }
    })
  }

  test("streaming precedes Finish; retained WAV is exact and published only after completion") {
    run(for {
      tuple <- fixture(true)
      (connection, _, saved) = tuple
      _ <- (for {
        start <- connection.start(AudioStart.Params(AgentId("test-streaming"), "test-1", Some(AudioLanguage.English)))
        started <- connection.take
        _ <- ZIO.succeed(assert(started.update.isInstanceOf[AudioUpdate.Started]))
        ack <- connection.append(AudioAppend.Params(start.recordingId, 0, encoded))
        partial <- connection.take
        before <- saved.get
        _ <- connection.finish(AudioFinish.Params(start.recordingId, 0))
        finalText <- connection.take
        persisting <- connection.take
        terminal <- connection.take
        bytes <- saved.get
        _ <- ZIO.succeed {
          assertEquals(ack.nextSequence, 1L)
          assertEquals(partial.update, AudioUpdate.TextPartial(segment, "provisional"))
          assertEquals(before, None)
          assertEquals(finalText.update, AudioUpdate.TextFinal(segment, "completed text"))
          assertEquals(persisting.update, AudioUpdate.Persisting)
          terminal.update match {
            case AudioUpdate.Completed(text, AudioStorageResult.Saved(_)) => assertEquals(text, "completed text")
            case other                                                    => fail(other.toString)
          }
          assertEquals(bytes.get.drop(44), pcm)
          assertEquals(bytes.get.size, 48)
          assertEquals(
            Seq(started.sequence, partial.sequence, finalText.sequence, persisting.sequence, terminal.sequence),
            Seq(1L, 2L, 3L, 4L, 5L)
          )
        }
      } yield ()).ensuring(connection.close)
    } yield ())
  }
  test("storage failure preserves a completed transcript with explicit Failed storage outcome") {
    run(for {
      tuple <- fixture(true, true)
      (connection, _, _) = tuple
      _ <- (for {
        start <- connection.start(AudioStart.Params(AgentId("test-streaming"), "test-2", Some(AudioLanguage.English)))
        _ <- connection.take
        _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
        _ <- connection.take
        _ <- connection.take
        terminal <- connection.take
      } yield assertEquals(terminal.update, AudioUpdate.Completed("completed text", AudioStorageResult.Failed)))
        .ensuring(connection.close)
    } yield ())
  }
  test("cancellation after storage commit admission never promises rollback or deletion") {
    run(for {
      committing <- Promise.make[Nothing, Unit]
      commit <- Promise.make[Nothing, Unit]
      blobs = new BlobOps {
        def readBlob(id: BlobId, timeout: Duration): IO[YallmoError, Blob] = ZIO.fail(YallmoError.BlobMissing(id))
        def beginBlobUpload(id: BlobId, total: Long): IO[YallmoError, BlobUploader] = ZIO.succeed(new BlobUploader {
          def blobId = id
          def append(offset: Long, bytes: Chunk[Byte]) = ZIO.succeed(offset + bytes.size)
          def complete = committing.succeed(()) *> commit.await.as(id)
          def abort = ZIO.unit
        })
      }
      service <- LiveAudioService.make(resolve(provider, true), blobs)
      connection <- service.open
      _ <- (for {
        start <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "commit-test", Some(AudioLanguage.English))
        )
        _ <- connection.take
        _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
        _ <- committing.await
        cancelled <- connection.cancel(start.recordingId).either
        _ <- commit.succeed(())
        _ <- connection.take
        _ <- connection.take
        terminal <- connection.take
      } yield {
        assert(cancelled.isLeft)
        assert(terminal.update.isInstanceOf[AudioUpdate.Completed])
      }).ensuring(connection.close)
    } yield ())
  }

  test("application-owned commit slots remain bounded after disconnect and retain their PCM accounting") {
    run(for {
      release <- Promise.make[Nothing, Unit]
      entered <- Ref.make(0)
      blobs = new BlobOps {
        def readBlob(id: BlobId, timeout: Duration): IO[YallmoError, Blob] = ZIO.fail(YallmoError.BlobMissing(id))
        def beginBlobUpload(id: BlobId, total: Long): IO[YallmoError, BlobUploader] = ZIO.succeed(new BlobUploader {
          def blobId = id
          def append(offset: Long, bytes: Chunk[Byte]) = ZIO.succeed(offset + bytes.size)
          def complete = (entered.update(_ + 1) *> release.await.as(id)).uninterruptible
          def abort = ZIO.unit
        })
      }
      service <- LiveAudioService.make(resolve(provider, true), blobs)
      connections <- ZIO.collectAll(List.fill(5)(service.open))
      _ <- ZIO.foreachDiscard(connections.take(4).zipWithIndex) { (connection, index) =>
        for {
          start <- connection.start(
            AudioStart.Params(AgentId("test-streaming"), s"commit-slot-$index", Some(AudioLanguage.English))
          )
          _ <- connection.take
          _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
          _ <- connection.take
          _ <- connection.take
        } yield ()
      }
      _ <- entered.get.repeatUntil(_ == 4)
      _ <- ZIO.addFinalizer(release.succeed(()).unit)
      _ <- ZIO.foreachDiscard(connections.take(4))(_.close)
      retained <- service.retainedPcmReservations
      slots <- service.pendingStorageCommits
      fifth = connections.last
      start <- fifth.start(AudioStart.Params(AgentId("test-streaming"), "commit-capacity", Some(AudioLanguage.English)))
      _ <- fifth.take
      _ <- fifth.finish(AudioFinish.Params(start.recordingId, -1))
      _ <- fifth.take
      _ <- fifth.take
      terminal <- fifth.take
      _ <- fifth.close
      _ <- release.succeed(())
      _ <- service.pendingStorageCommits.repeatUntil(_ == 0)
      cleaned <- service.retainedPcmReservations
    } yield {
      assertEquals((retained, slots, cleaned), (4, 4, 0))
      assertEquals(terminal.update, AudioUpdate.Completed("completed text", AudioStorageResult.Failed))
    })
  }

  test("global reservations reject excess recordings and disconnect releases capacity") {
    run(for {
      tuple <- fixture(false)
      (first, service, _) = tuple
      others <- ZIO.collectAll(List.fill(16)(service.open))
      active = first :: others.take(15)
      _ <- (for {
        _ <- ZIO.foreachDiscard(active.zipWithIndex) { (connection, index) =>
          connection.start(
            AudioStart.Params(AgentId("test-streaming"), s"capacity-$index", Some(AudioLanguage.English))
          )
        }
        rejected <- others.last
          .start(AudioStart.Params(AgentId("test-streaming"), "excess", Some(AudioLanguage.English)))
          .either
        _ <- first.close
        admitted <- others.last.start(
          AudioStart.Params(AgentId("test-streaming"), "released", Some(AudioLanguage.English))
        )
      } yield {
        assertEquals(rejected, Left(YallmoError.AudioStreamBusy))
        assert(admitted.recordingId.value.nonEmpty)
      }).ensuring(ZIO.foreachDiscard(first :: others)(_.close))
    } yield ())
  }

  test("bounded provider input rejects overflow explicitly without storing or replaying samples") {
    val stalled = new LlmProviderAudioStreaming {
      def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
        ZStream.succeed(AudioStreamEvent.Started("stalled")) ++ ZStream.never
    }
    run(for {
      tuple <- fixture(true, recognition = stalled)
      (connection, _, saved) = tuple
      _ <- (for {
        start <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "backpressure", Some(AudioLanguage.English))
        )
        _ <- connection.take
        _ <- ZIO.foreachDiscard(0L until 12L)(n => connection.append(AudioAppend.Params(start.recordingId, n, encoded)))
        overflow <- connection.append(AudioAppend.Params(start.recordingId, 12, encoded)).either
        terminal <- connection.take
        stored <- saved.get
      } yield {
        assert(overflow.isLeft)
        assert(terminal.update.isInstanceOf[AudioUpdate.Failed])
        assertEquals(stored, None)
      }).ensuring(connection.close)
    } yield ())
  }

  test("the 30-second PCM byte budget is exact even when audio is sent faster than realtime") {
    val data = Base64.getEncoder.encodeToString(Array.fill[Byte](6400)(0))
    run(for {
      tuple <- fixture(false)
      (connection, _, _) = tuple
      _ <- (for {
        start <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "byte-limit", Some(AudioLanguage.English))
        )
        _ <- connection.take
        _ <- ZIO.foreachDiscard(0L until 150L) { n =>
          connection.append(AudioAppend.Params(start.recordingId, n, data)) *> connection.take
        }
        rejected <- connection.append(AudioAppend.Params(start.recordingId, 150, encoded)).either
        terminal <- connection.take
      } yield {
        assert(rejected.isLeft)
        assert(terminal.update.isInstanceOf[AudioUpdate.Failed])
      }).ensuring(connection.close)
    } yield ())
  }

  test("notification overflow fails the connection explicitly instead of silently dropping terminal events") {
    run(for {
      stopped <- Promise.make[Nothing, Unit]
      flooding = new LlmProviderAudioStreaming {
        def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
          (ZStream.succeed(AudioStreamEvent.Started("flooding")) ++
            ZStream.fromIterable(1 to 40).map(_ => AudioStreamEvent.TextPartial(segment, "revision")) ++ ZStream.never)
            .ensuring(stopped.succeed(()).unit)
      }
      tuple <- fixture(false, recognition = flooding)
      (connection, _, _) = tuple
      _ <- (for {
        _ <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "notification-limit", Some(AudioLanguage.English))
        )
        _ <- stopped.await
        result <- connection.take.forever.either
      } yield assert(result.isLeft)).ensuring(connection.close)
    } yield ())
  }

  test("provider EOF without explicit completion fails recognition and never persists audio") {
    val missingCompletion = new LlmProviderAudioStreaming {
      def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
        ZStream.succeed(AudioStreamEvent.Started("incomplete")) ++ audio.drain
    }
    run(for {
      tuple <- fixture(true, recognition = missingCompletion)
      (connection, _, saved) = tuple
      _ <- (for {
        start <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "incomplete", Some(AudioLanguage.English))
        )
        _ <- connection.take
        _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
        terminal <- connection.take
        stored <- saved.get
      } yield {
        assert(terminal.update.isInstanceOf[AudioUpdate.Failed])
        assertEquals(stored, None)
      }).ensuring(connection.close)
    } yield ())
  }

  test("recording IDs are connection-owned; sequence gaps fail and precommit cancel stores nothing") {
    run(for {
      tuple <- fixture(true)
      (connection, service, saved) = tuple
      other <- service.open
      _ <- (for {
        start <- connection.start(AudioStart.Params(AgentId("test-streaming"), "test-3", Some(AudioLanguage.English)))
        _ <- connection.take
        wrongOwner <- other.append(AudioAppend.Params(start.recordingId, 0, encoded)).either
        gap <- connection.append(AudioAppend.Params(start.recordingId, 1, encoded)).either
        terminal <- connection.take
        _ <- connection.cancel(start.recordingId)
        stored <- saved.get
      } yield {
        assert(wrongOwner.isLeft)
        assert(gap.isLeft)
        assert(terminal.update.isInstanceOf[AudioUpdate.Failed])
        assertEquals(stored, None)
      }).ensuring(connection.close *> other.close)
    } yield ())
  }
}
