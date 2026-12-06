package fmgp.yallmo.rag

import ai.onnxruntime.{OnnxTensor, OrtEnvironment, OrtSession}
import zio.*

import java.nio.LongBuffer
import scala.jdk.CollectionConverters.*

/** ONNX Runtime adapter for BERT-style embedding models with `input_ids`, `attention_mask`, and `token_type_ids`.
  *
  * The first model output must be `last_hidden_state` with shape `[1, tokens, dimensions]`. The service performs
  * masked-mean pooling and L2 normalization, as prescribed by the selected MiniLM sentence-transformer model.
  */
final class OnnxEmbeddingService private (
    config: OnnxEmbeddingConfig,
    tokenizer: Tokenizer,
    environment: OrtEnvironment,
    session: OrtSession,
    nativeInference: OnnxEmbeddingService.NativeInference
) extends EmbeddingService:
  override def preparePassages(text: String): IO[RagError, Chunk[String]] =
    tokenizer.split(text, config.maxTokens)

  override def preparePassages(text: String, maxPassages: Int): IO[RagError, Chunk[String]] =
    tokenizer.split(text, config.maxTokens, maxPassages)

  override def embed(texts: Chunk[String]): IO[RagError, Chunk[Embedding]] =
    ZIO.foreachPar(texts)(embedOne).withParallelism(config.inferenceParallelism)

  private def embedOne(text: String): IO[RagError, Embedding] =
    for
      tokenized <- tokenizer.encode(text, config.maxTokens)
      embedding <- run(tokenized)
    yield embedding

  private def run(input: TokenizedInput): IO[RagError, Embedding] =
    nativeInference
      .run {
        val shape = Array(1L, config.maxTokens.toLong)
        scala.util.Using.Manager { use =>
          val inputIds = use(tensor(input.inputIds, shape))
          val attentionMask = use(tensor(input.attentionMask, shape))
          val tokenTypeIds = use(tensor(input.tokenTypeIds, shape))
          val result = use(
            session.run(
              Map(
                "input_ids" -> inputIds,
                "attention_mask" -> attentionMask,
                "token_type_ids" -> tokenTypeIds
              ).asJava
            )
          )
          result.get(0).getValue.asInstanceOf[Array[Array[Array[Float]]]]
        }.get
      }
      .mapError(error => RagError.Inference("ONNX embedding inference failed", error))
      .flatMap(values => ZIO.fromEither(maskedMean(values, input.attentionMask)))

  private def tensor(values: Chunk[Long], shape: Array[Long]): OnnxTensor =
    OnnxTensor.createTensor(environment, LongBuffer.wrap(values.toArray), shape)

  private def maskedMean(
      hiddenStates: Array[Array[Array[Float]]],
      attentionMask: Chunk[Long]
  ): Either[RagError, Embedding] =
    for
      tokens <- hiddenStates.headOption.toRight(RagError.InvalidModelOutput("Model returned no batch output"))
      dimensions <- tokens.headOption
        .map(_.length)
        .filter(_ > 0)
        .toRight(
          RagError.InvalidModelOutput("Model returned no embedding dimensions")
        )
      _ <- Either.cond(
        tokens.length == attentionMask.length,
        (),
        RagError.InvalidModelOutput("Model output token count does not match the tokenizer input")
      )
      included = tokens.zip(attentionMask).collect { case (vector, 1L) => vector }
      _ <- Either.cond(included.nonEmpty, (), RagError.InvalidModelOutput("Tokenizer produced an empty attention mask"))
      _ <- Either.cond(
        included.forall(_.length == dimensions),
        (),
        RagError.InvalidModelOutput("Model returned inconsistent embedding dimensions")
      )
      averaged = Chunk.fromIterable(
        (0 until dimensions).map(index => (included.iterator.map(_(index).toDouble).sum / included.size).toFloat)
      )
      embedding <- Embedding.normalized(averaged)
    yield embedding

object OnnxEmbeddingService:
  val layer: ZLayer[OnnxEmbeddingConfig & Tokenizer, RagError, EmbeddingService] =
    ZLayer.scoped {
      for
        config <- ZIO.service[OnnxEmbeddingConfig]
        tokenizer <- ZIO.service[Tokenizer]
        runtime <- openRuntime(config)
      yield new OnnxEmbeddingService(config, tokenizer, runtime.environment, runtime.session, runtime.inference)
    }

  def open(config: OnnxEmbeddingConfig, tokenizer: Tokenizer): ZIO[Scope, RagError, EmbeddingService] =
    for runtime <- openRuntime(config)
    yield new OnnxEmbeddingService(config, tokenizer, runtime.environment, runtime.session, runtime.inference)

  private final case class Runtime(environment: OrtEnvironment, session: OrtSession, inference: NativeInference)

  private def openRuntime(config: OnnxEmbeddingConfig): ZIO[Scope, RagError, Runtime] =
    ZIO.acquireRelease(
      ZIO
        .attemptBlocking {
          val environment = OrtEnvironment.getEnvironment()
          val options = new OrtSession.SessionOptions()
          try
            Runtime(
              environment,
              environment.createSession(config.modelPath.toString, options),
              new NativeInference(config.inferenceParallelism)
            )
          finally options.close()
        }
        .mapError(error => RagError.ModelLoad(s"Unable to load ONNX model '${config.modelPath}'", error))
    )(runtime => ZIO.attemptBlocking { runtime.inference.close(); runtime.session.close() }.orDie)

  /** Caller cancellation never frees a running native permit. Admission is bounded (one waiting task per worker).
    * Closing cancels pending/waiting tasks and drains actual native work before session.close. Native calls cannot be
    * preempted: caller deadlines bound waiting, but scope finalization may wait indefinitely for a stuck native call.
    */
  private[rag] final class NativeInference(parallelism: Int) {
    private val permits = new java.util.concurrent.Semaphore(parallelism, true)
    private val monitor = new Object
    private var accepting = true
    private val leases = scala.collection.mutable.Set.empty[Lease]

    private enum Phase { case Pending, Waiting, Running, Finished }

    private final class Lease {
      private var phase = Phase.Pending
      @volatile private var cancelled = false
      private var thread: Thread = null

      def cancel(): Unit = monitor.synchronized {
        cancelled = true
        phase match {
          case Phase.Pending => finish()
          case Phase.Waiting => thread.interrupt()
          case _             => ()
        }
      }

      private def finish(): Unit = monitor.synchronized {
        phase = Phase.Finished
        leases.remove(this)
        monitor.notifyAll()
      }

      def execute[A](operation: => A): A = {
        var acquired = false
        try {
          monitor.synchronized {
            if phase != Phase.Pending || cancelled || !accepting then
              throw new InterruptedException("Native inference cancelled")
            phase = Phase.Waiting
            thread = Thread.currentThread()
          }
          permits.acquire()
          acquired = true
          monitor.synchronized {
            if cancelled || !accepting then throw new InterruptedException("Native inference cancelled")
            phase = Phase.Running
          }
          operation
        } finally {
          if acquired then permits.release()
          if cancelled then { Thread.interrupted(); () }
          finish()
        }
      }
    }

    private[rag] def outstanding: Int = monitor.synchronized(leases.size)
    private[rag] def isClosing: Boolean = monitor.synchronized(!accepting)

    private def admit(): Lease = monitor.synchronized {
      if !accepting || leases.size >= parallelism * 2 then
        throw new IllegalStateException("Native inference unavailable")
      val lease = new Lease
      leases.add(lease)
      lease
    }

    def run[A](operation: => A): Task[A] =
      ZIO.acquireReleaseWith(ZIO.attempt(admit()))(lease => ZIO.succeed(lease.cancel())) { lease =>
        ZIO.attemptBlocking(lease.execute(operation)).disconnect
      }

    def close(): Unit = monitor.synchronized {
      accepting = false
      leases.toVector.foreach(_.cancel())
      while leases.nonEmpty do monitor.wait()
    }
  }
