package fmgp.yallmo.server.application

import fmgp.yallmo.model.{AgentId, BlobId, StreamingAudioAgent, YallmoError}
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.BlobOps
import fmgp.yallmo.server.protocol.AudioRecordingId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.nio.{ByteBuffer, ByteOrder}
import java.util.Base64
import zio.*
import zio.stream.ZStream

/** Application-wide fixed PCM reservations. Preview and recording ownership never enter chat execution/history. */
final class LiveAudioService private (
    resolve: AgentId => IO[YallmoError, StreamingAudioAgent[Any]],
    blobs: BlobOps,
    reservations: Ref[Int],
    commits: Ref[Int]
) {
  import LiveAudioService.*

  /** Retained admission accounting includes commits transferred out of a closed browser connection. */
  private[yallmo] def retainedPcmReservations: UIO[Int] = reservations.get
  private[yallmo] def pendingStorageCommits: UIO[Int] = commits.get

  def open: URIO[Scope, Connection] = for {
    owner <- ZIO.service[Scope]
    scope <- owner.fork
    current <- Ref.Synchronized.make(Option.empty[Recording])
    updates <- Queue.dropping[AudioUpdated.Params](32)
    closed <- Ref.make(false)
    failure <- Promise.make[Nothing, String]
    _ <- scope.addFinalizerExit(_ => updates.shutdown)
  } yield new Connection(owner, scope, current, updates, closed, failure)

  final class Connection private[LiveAudioService] (
      owner: Scope,
      private[server] val scope: Scope.Closeable,
      current: Ref.Synchronized[Option[Recording]],
      updates: Queue[AudioUpdated.Params],
      closed: Ref[Boolean],
      failure: Promise[Nothing, String]
  ) {
    def take: IO[String, AudioUpdated.Params] = updates.take.raceFirst(failure.await.flatMap(ZIO.fail(_)))
    def close: UIO[Unit] = current.updateZIO(value => closed.set(true).as(value)) *> scope.close(Exit.unit)

    def start(request: AudioStart.Params): IO[YallmoError, AudioStart.Result] = for {
      _ <- ZIO
        .fail(YallmoError.InvalidConfig("Invalid audio nonce"))
        .unless(
          request.nonce.nonEmpty && request.nonce.length <= 100 && request.nonce
            .forall(c => c.isLetterOrDigit || c == '-')
        )
      agent <- resolve(request.agentId)
      recording <- current.modifyZIO {
        case Some(value) => ZIO.fail(YallmoError.AudioStreamBusy).as((value, Some(value)))
        case None        =>
          ZIO.uninterruptible {
            for {
              isClosed <- closed.get
              _ <- ZIO.fail(YallmoError.AudioStreamFailed("Connection closed")).when(isClosed)
              admitted <- reservations.modify(count =>
                (count < MaxReservations, if count < MaxReservations then count + 1 else count)
              )
              _ <- ZIO.fail(YallmoError.AudioStreamBusy).unless(admitted)
              queue <- Queue.dropping[Option[AudioChunk]](12)
              state <- Ref.Synchronized.make(BufferState())
              ready <- Promise.make[YallmoError, Unit]
              sequence <- Ref.make(0L)
              fiber <- Promise.make[Nothing, Fiber.Runtime[Nothing, Unit]]
              recording = Recording(AudioRecordingId.fresh(), request.nonce, queue, state, ready, sequence, fiber)
              run = workflow(recording, agent, request.language)
                .catchAll(error =>
                  recording.ready.fail(error).unit *> notify(
                    recording,
                    AudioUpdate.Failed("audio_failed", safeMessage(error))
                  ).ignore
                )
                .onInterrupt(
                  recording.ready.fail(YallmoError.AudioStreamFailed("Recording cancelled")).unit *>
                    recording.state.get.flatMap(state =>
                      notify(
                        recording,
                        state.failure.fold[AudioUpdate](AudioUpdate.Cancelled)(error =>
                          AudioUpdate.Failed("audio_failed", safeMessage(error))
                        )
                      ).ignore
                    )
                )
                .ensuring(
                  queue.shutdown *> recording.state.get
                    .flatMap(state => ZIO.unless(state.transferred)(reservations.update(_ - 1))) *>
                    current.update(_.filterNot(_.id == recording.id))
                )
              running <- run.interruptible.forkIn(scope)
              _ <- fiber.succeed(running)
            } yield (recording, Some(recording))
          }
      }
      _ <- recording.ready.await
        .timeoutFail(YallmoError.AudioStreamTimedOut("start"))(15.seconds)
        .tapError(error => stop(recording.id, Some(error)).ignore)
    } yield AudioStart.Result(recording.id)

    def append(request: AudioAppend.Params): IO[YallmoError, AudioAppend.Result] = (for {
      recording <- owned(request.recordingId)
      _ <- ZIO.fail(invalid).when(request.dataBase64.length > 8536)
      bytes <- ZIO.attempt(Chunk.fromArray(Base64.getDecoder.decode(request.dataBase64))).mapError(_ => invalid)
      chunk <- ZIO.fromEither(AudioChunk.from(bytes))
      next <- recording.state.modifyZIO { state =>
        if state.cancelled || state.finishing || request.sequence != state.nextSequence || state.bytes + bytes.size > MaxBytes
        then ZIO.fail(invalid)
        else
          recording.queue.offer(Some(chunk)).flatMap { accepted =>
            ZIO
              .fail(YallmoError.AudioStreamFailed("Audio admission queue full"))
              .unless(accepted)
              .as(
                (
                  state.nextSequence + 1,
                  state.copy(
                    nextSequence = state.nextSequence + 1,
                    bytes = state.bytes + bytes.size,
                    chunks = state.chunks :+ bytes
                  )
                )
              )
          }
      }
    } yield AudioAppend.Result(next)).tapError(error => stop(request.recordingId, Some(error)).ignore)

    def finish(request: AudioFinish.Params): IO[YallmoError, Unit] = for {
      recording <- owned(request.recordingId)
      _ <- recording.state
        .modifyZIO { state =>
          if state.cancelled || state.finishing || request.finalSequence != state.nextSequence - 1 then
            ZIO.fail(invalid)
          else
            recording.queue.offer(None).flatMap { accepted =>
              ZIO
                .fail(YallmoError.AudioStreamFailed("Audio admission queue full"))
                .unless(accepted)
                .as(((), state.copy(finishing = true)))
            }
        }
        .tapError(error => stop(recording.id, Some(error)).ignore)
    } yield ()

    /** Once commit starts cancellation cannot promise rollback; disconnect still owns and awaits cleanup. */
    def cancel(id: AudioRecordingId): IO[YallmoError, Unit] = stop(id, None)

    private def stop(id: AudioRecordingId, failure: Option[YallmoError]): IO[YallmoError, Unit] = current.get.flatMap {
      case Some(recording) if recording.id == id =>
        recording.state
          .modify { state =>
            (
              !state.committing,
              if state.committing then state else state.copy(cancelled = true, failure = failure.orElse(state.failure))
            )
          }
          .flatMap {
            case false =>
              ZIO.fail(YallmoError.AudioStreamFailed("Storage commit already started; recording may be retained"))
            case true => recording.fiber.await.flatMap(_.interruptFork)
          }
      case _ => ZIO.unit
    }

    private def owned(id: AudioRecordingId): IO[YallmoError, Recording] =
      current.get.flatMap(value => ZIO.fromOption(value.filter(_.id == id)).orElseFail(invalid))

    private def notify(recording: Recording, update: AudioUpdate): IO[YallmoError, Unit] = for {
      n <- recording.sequence.updateAndGet(_ + 1)
      offered <- updates.offer(AudioUpdated.Params(recording.id, recording.nonce, n, update))
      _ <- (failure.succeed("Audio notification consumer is too slow; reconnect") *>
        ZIO.fail(YallmoError.AudioStreamFailed("Audio notification consumer is too slow"))).unless(offered)
    } yield ()

    private def workflow(
        recording: Recording,
        agent: StreamingAudioAgent[Any],
        language: Option[AudioLanguage]
    ): IO[YallmoError, Unit] = for {
      finals <- Ref.make(Vector.empty[String])
      done <- Ref.make(false)
      _ <- agent
        .transcribe(
          ZStream
            .fromQueue(recording.queue)
            .timeoutFail(YallmoError.AudioStreamTimedOut("audio input"))(10.seconds)
            .takeWhile(_.nonEmpty)
            .map(_.get),
          language
        )
        .runForeach {
          case AudioStreamEvent.Started(model) =>
            notify(recording, AudioUpdate.Started(model)) *> recording.ready.succeed(()).unit
          case AudioStreamEvent.TextPartial(id, text) => notify(recording, AudioUpdate.TextPartial(id, text))
          case AudioStreamEvent.TextFinal(id, text)   =>
            finals.update(_ :+ text) *> notify(recording, AudioUpdate.TextFinal(id, text))
          case AudioStreamEvent.Completed => done.set(true)
        }
        .timeoutFail(YallmoError.AudioStreamTimedOut("recording"))(45.seconds)
      completed <- done.get
      _ <- ZIO.fail(YallmoError.ProtocolFailure("Audio provider ended without completion")).unless(completed)
      storage <- if agent.persistAudio then persist(recording) else ZIO.succeed(AudioStorageResult.NotRequested)
      text <- finals.get.map(_.filter(_.nonEmpty).mkString(" "))
      state <- recording.state.get
      _ <- ZIO.interrupt.when(state.cancelled)
      _ <- notify(recording, AudioUpdate.Completed(text, storage))
    } yield ()

    private def persist(recording: Recording): IO[YallmoError, AudioStorageResult] =
      (for {
        _ <- notify(recording, AudioUpdate.Persisting)
        state <- recording.state.get
        bytes = wav(state.chunks, state.bytes)
        id = BlobId.fresh()
        saved <- ZIO.scoped {
          for {
            transferred <- Ref.make(false)
            uploader <- ZIO.acquireRelease(blobs.beginBlobUpload(id, bytes.size.toLong))(uploader =>
              transferred.get.flatMap(owned => ZIO.unless(owned)(uploader.abort.ignore))
            )
            _ <- ZIO.foldLeft(bytes.grouped(65536).toList)(0L)((offset, chunk) => uploader.append(offset, chunk))
            result <- Promise.make[Nothing, AudioStorageResult]
            _ <- ZIO.uninterruptible {
              for {
                admitted <- commits.modify(count =>
                  (count < MaxCommits, if count < MaxCommits then count + 1 else count)
                )
                _ <- ZIO.fail(YallmoError.AudioStreamBusy).unless(admitted)
                accepted <- recording.state.modify { current =>
                  if current.cancelled then (false, current)
                  else
                    (
                      true,
                      current.copy(committing = true, transferred = true, storageId = Some(id), chunks = Vector.empty)
                    )
                }
                _ <- (commits.update(_ - 1) *> ZIO.fail(YallmoError.AudioStreamFailed("Recording cancelled"))).unless(
                  accepted
                )
                _ <- transferred.set(true)
                // Ownership transfers to the application, including the original PCM reservation and commit slot.
                // A timed-out wait/disconnect cannot force uninterruptible publication to stop or free its bytes.
                _ <- uploader.complete
                  .foldCauseZIO(
                    _ => result.succeed(AudioStorageResult.Uncertain(id)).unit,
                    saved => result.succeed(AudioStorageResult.Saved(saved)).unit
                  )
                  .ensuring(uploader.abort.ignore *> reservations.update(_ - 1) *> commits.update(_ - 1))
                  .interruptible
                  .forkIn(owner)
              } yield ()
            }
            outcome <- result.await.timeout(10.seconds)
          } yield outcome.getOrElse(AudioStorageResult.Uncertain(id))
        }
      } yield saved)
        .timeoutFail(YallmoError.AudioStreamTimedOut("storage preparation"))(15.seconds)
        .catchAll(_ =>
          recording.state.get.map(state =>
            // The commit waiter normally times out first. Once ownership transfers, never imply definite failure.
            state.storageId.fold[AudioStorageResult](AudioStorageResult.Failed)(AudioStorageResult.Uncertain(_))
          )
        )

  }
}

object LiveAudioService {
  val MaxBytes = 960000
  val MaxCommits = 4 // Retained uploader staging remains counted until definitive publication/cleanup.
  val MaxReservations = 16 // 15.36 MB PCM, below the 16 MiB reservation budget; copies remain bounded separately.
  private val invalid = YallmoError.ProtocolFailure("Invalid audio recording, sequence or size")
  private final case class BufferState(
      nextSequence: Long = 0,
      bytes: Int = 0,
      chunks: Vector[Chunk[Byte]] = Vector.empty,
      finishing: Boolean = false,
      committing: Boolean = false,
      transferred: Boolean = false,
      storageId: Option[BlobId] = None,
      cancelled: Boolean = false,
      failure: Option[YallmoError] = None
  )
  private final case class Recording(
      id: AudioRecordingId,
      nonce: String,
      queue: Queue[Option[AudioChunk]],
      state: Ref.Synchronized[BufferState],
      ready: Promise[YallmoError, Unit],
      sequence: Ref[Long],
      fiber: Promise[Nothing, Fiber.Runtime[Nothing, Unit]]
  )

  def make(
      resolve: AgentId => IO[YallmoError, StreamingAudioAgent[Any]],
      blobs: BlobOps
  ): UIO[LiveAudioService] =
    for {
      reservations <- Ref.make(0)
      commits <- Ref.make(0)
    } yield new LiveAudioService(resolve, blobs, reservations, commits)

  private def safeMessage(error: YallmoError): String = error match {
    case YallmoError.AudioStreamBusy          => "Audio engine is busy"
    case _: YallmoError.InvalidConfig         => "Audio configuration was rejected"
    case _: YallmoError.AuthenticationFailure => "Audio engine authentication failed"
    case _: YallmoError.AudioStreamTimedOut   => "Audio recording timed out"
    case _ => "Live dictation failed; finalized preview text can be recovered manually"
  }

  /** Canonical little-endian mono PCM WAV, constructed only after recognition succeeds. */
  private[application] def wav(chunks: Vector[Chunk[Byte]], size: Int): Chunk[Byte] = {
    val buffer = ByteBuffer.allocate(size + 44).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(size + 36)
    buffer.put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16)
    buffer.putShort(1.toShort).putShort(1.toShort).putInt(16000).putInt(32000).putShort(2.toShort).putShort(16.toShort)
    buffer.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(size)
    chunks.foreach(chunk => buffer.put(chunk.toArray))
    Chunk.fromArray(buffer.array())
  }
}
