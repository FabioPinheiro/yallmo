package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.agents.StreamingTranscriberAgent
import fmgp.yallmo.orchestration.config.StreamingTranscriberConfig
import fmgp.yallmo.server.application.LiveAudioService
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.nio.file.Files
import java.util.Comparator
import munit.FunSuite
import zio.*
import zio.stream.ZStream

/** Actual BlobOpsUtils uploader and filesystem publication, gated before the atomic filesystem write. */
final class LiveAudioStorageSuite extends FunSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(45, "seconds")
  private def resolve(provider: LlmProviderAudioStreaming, retain: Boolean)(
      id: AgentId
  ): IO[YallmoError, StreamingAudioAgent[Any]] =
    if id == AgentId("test-streaming") then
      ZIO.succeed(new StreamingTranscriberAgent(id, provider, StreamingTranscriberConfig(persistAudio = retain)))
    else ZIO.fail(YallmoError.UnknownAgent(id))

  private def run[A](effect: ZIO[Scope, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe.run(ZIO.scoped(effect)).getOrThrowFiberFailure()
  }
  private val provider = new LlmProviderAudioStreaming {
    def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
      ZStream.succeed(AudioStreamEvent.Started("test")) ++ audio.drain ++
        ZStream(AudioStreamEvent.TextFinal(AudioSegmentId.fresh(), "usable transcript"), AudioStreamEvent.Completed)
  }

  for (lateFailure <- List(false, true))
    test(s"actual stalled commit preserves transcript, ownership and registry progress (lateFailure=$lateFailure)") {
      run(for {
        root <- ZIO.acquireRelease(ZIO.attempt(Files.createTempDirectory("live-storage-")))(root =>
          ZIO.succeed {
            val paths = Files.walk(root)
            try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
            finally paths.close()
          }
        )
        base <- StorageFS.open(root)
        registry <- BlobOpsUtils.registry
        entered <- Promise.make[Nothing, BlobId]
        release <- Promise.make[Nothing, Unit]
        finished <- Promise.make[Nothing, Unit]
        gatedId <- Ref.make(Option.empty[BlobId])
        storage = new Storage {
          export base.{
            getMessage,
            listMessages,
            putMessage,
            listBlobIds,
            listSessions,
            createSession,
            updateSessionInfo,
            setSessionArchived,
            loadSession,
            addSessionAgent,
            putMessagesAndUpdateSession,
            compareAndSetSessionHead,
            fork,
            getBlob
          }
          def putBlob(blob: Blob): IO[YallmoError, Unit] = gatedId
            .modify {
              case None     => (true, Some(blob.id))
              case previous => (previous.contains(blob.id), previous)
            }
            .flatMap {
              case false => base.putBlob(blob)
              case true  =>
                (entered.succeed(blob.id) *> release.await *>
                  (if lateFailure then
                     ZIO.fail(YallmoError.StorageFailure("gated publication failed", new RuntimeException("private")))
                   else base.putBlob(blob))).ensuring(finished.succeed(()).unit).uninterruptible
            }
          def readBlob(id: BlobId, timeout: Duration = Duration.Zero) = BlobOpsUtils.read(this, registry, id, timeout)
          def beginBlobUpload(id: BlobId, bytes: Long) = BlobOpsUtils.begin(this, registry, id, bytes)
        }
        service <- LiveAudioService.make(resolve(provider, true), storage)
        connection <- service.open
        start <- connection.start(
          AudioStart.Params(AgentId("test-streaming"), "stalled-storage", Some(AudioLanguage.English))
        )
        _ <- connection.take
        _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
        id <- entered.await
        _ <- ZIO.addFinalizer(release.succeed(()).unit)
        _ <- connection.take // final text
        _ <- connection.take // Persisting
        terminal <- connection.take.timeoutFail(new AssertionError("commit response wait exceeded bound"))(12.seconds)
        missing <- storage.readBlob(id).either
        reserved <- service.retainedPcmReservations
        pending <- service.pendingStorageCommits
        _ <- connection.close.timeoutFail(new AssertionError("disconnect waited for publication"))(1.second)
        retainedAfterClose <- service.retainedPcmReservations
        // Existing and new registry operations remain usable while the first publication is stalled.
        other <- storage
          .beginBlobUpload(BlobId.fresh(), 2)
          .timeoutFail(new AssertionError("registry held during publication"))(1.second)
        _ <- other.append(0, Chunk[Byte](1, 2))
        _ <- other.complete
        extra <- storage.beginBlobUpload(BlobId.fresh(), 0)
        _ <- extra.abort
        _ <- release.succeed(())
        _ <- finished.await
        _ <- (ZIO.yieldNow *> service.pendingStorageCommits).repeatUntil(_ == 0)
        released <- service.retainedPcmReservations
        reconciled <- storage.readBlob(id).either
        _ <- ZIO.succeed {
          assertEquals(terminal.update, AudioUpdate.Completed("usable transcript", AudioStorageResult.Uncertain(id)))
          assertEquals(missing, Left(YallmoError.BlobMissing(id)))
          assertEquals((reserved, pending, retainedAfterClose, released), (1, 1, 1, 0))
          if lateFailure then assert(reconciled.isLeft)
          else {
            val wav = reconciled.toOption.get.bytes
            assertEquals(wav.size, 44)
            assertEquals(new String(wav.take(4).toArray, java.nio.charset.StandardCharsets.US_ASCII), "RIFF")
          }
        }
      } yield ())
    }

  test("disconnect before the response deadline transfers cleanup to the application, not the connection") {
    run(for {
      registry <- BlobOpsUtils.registry
      base <- StorageInMemory.make
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      storage = new Storage {
        export base.{
          getMessage,
          listMessages,
          putMessage,
          listBlobIds,
          listSessions,
          createSession,
          updateSessionInfo,
          setSessionArchived,
          loadSession,
          addSessionAgent,
          putMessagesAndUpdateSession,
          compareAndSetSessionHead,
          fork,
          getBlob
        }
        def putBlob(blob: Blob) = (entered.succeed(()) *> release.await *> base.putBlob(blob)).uninterruptible
        def readBlob(id: BlobId, timeout: Duration = Duration.Zero) = BlobOpsUtils.read(this, registry, id, timeout)
        def beginBlobUpload(id: BlobId, bytes: Long) = BlobOpsUtils.begin(this, registry, id, bytes)
      }
      service <- LiveAudioService.make(resolve(provider, true), storage)
      connection <- service.open
      start <- connection.start(
        AudioStart.Params(AgentId("test-streaming"), "disconnect-storage", Some(AudioLanguage.English))
      )
      _ <- connection.finish(AudioFinish.Params(start.recordingId, -1))
      _ <- entered.await
      _ <- ZIO.addFinalizer(release.succeed(()).unit)
      _ <- connection.close.timeoutFail(new AssertionError("unbounded connection cleanup"))(1.second)
      retained <- service.retainedPcmReservations
      _ <- release.succeed(())
      _ <- (ZIO.yieldNow *> service.pendingStorageCommits).repeatUntil(_ == 0)
    } yield assertEquals(retained, 1))
  }
  for (reading <- List(false, true))
    test(s"external storage checks never retain the upload registry permit (reading=$reading)") {
      run(for {
        base <- StorageInMemory.make
        registry <- BlobOpsUtils.registry
        blocked = BlobId.fresh()
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        _ <- ZIO.when(reading)(base.putBlob(Blob(blocked, Chunk[Byte](3, 4))))
        storage = new Storage {
          export base.{
            getMessage,
            listMessages,
            putMessage,
            listBlobIds,
            listSessions,
            createSession,
            updateSessionInfo,
            setSessionArchived,
            loadSession,
            addSessionAgent,
            putMessagesAndUpdateSession,
            compareAndSetSessionHead,
            fork,
            putBlob
          }
          def getBlob(id: BlobId) =
            if id == blocked then entered.succeed(()) *> release.await *> base.getBlob(id) else base.getBlob(id)
          def readBlob(id: BlobId, timeout: Duration = Duration.Zero) = BlobOpsUtils.read(this, registry, id, timeout)
          def beginBlobUpload(id: BlobId, bytes: Long) = BlobOpsUtils.begin(this, registry, id, bytes)
        }
        existing <- storage.beginBlobUpload(BlobId.fresh(), 2)
        operation =
          if reading then storage.readBlob(blocked).unit else storage.beginBlobUpload(blocked, 0).flatMap(_.abort)
        check <- operation.forkScoped
        _ <- entered.await
        _ <- ZIO.addFinalizer(release.succeed(()).unit)
        _ <- existing
          .append(0, Chunk[Byte](1, 2))
          .timeoutFail(new AssertionError("storage check held registry permit"))(1.second)
        other <- storage
          .beginBlobUpload(BlobId.fresh(), 0)
          .timeoutFail(new AssertionError("begin blocked behind registry permit"))(1.second)
        _ <- other.abort
        _ <- existing.abort
        _ <- release.succeed(())
        _ <- check.join
      } yield ())
    }

}
