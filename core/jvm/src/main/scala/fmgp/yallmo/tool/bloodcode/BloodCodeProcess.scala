package fmgp.yallmo.tool.bloodcode

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import zio.*

/** JVM transport only. Containment and descendant cleanup after a launcher crash belong to the trusted launcher. */
private[bloodcode] object BloodCodeProcess {
  private val StderrLimit = 64 * 1024

  final case class Output(exitCode: Int, stdout: Array[Byte], stderr: Array[Byte])

  def executable(configured: String): Task[Path] = ZIO.attemptBlocking {
    val path = Path.of(configured)
    if !path.isAbsolute then throw new IllegalArgumentException("BloodCode executable must be an absolute path")
    val canonical = path.toRealPath()
    if !Files.isRegularFile(canonical) || !Files.isExecutable(canonical) then
      throw new IllegalArgumentException("BloodCode executable must be an executable file")
    canonical
  }

  def run(
      executable: Path,
      arguments: List[String],
      source: Array[Byte],
      stdoutLimit: Int,
      timeout: Duration
  ): Task[Output] = ZIO.scoped {
    ZIO
      .acquireRelease(ZIO.attemptBlocking {
        val builder = new ProcessBuilder((executable.toString :: arguments).asJava)
        builder.directory(executable.getRoot.toFile)
        builder.environment().clear()
        builder.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin")
        new Child(builder.start())
      })(_.stop)
      .flatMap { child =>
        val process = child.process
        val write = ZIO.attemptBlockingCancelable {
          val stdin = process.getOutputStream
          try stdin.write(source)
          finally stdin.close()
        }(child.stop)
        val stdout = ZIO.attemptBlockingCancelable(read(process.getInputStream, "stdout", stdoutLimit))(child.stop)
        val stderr = ZIO.attemptBlockingCancelable(read(process.getErrorStream, "stderr", StderrLimit))(child.stop)
        val exit = ZIO.attemptBlockingInterrupt(process.waitFor())
        val output = stdout.zipWithPar(stderr)((_, _)).zipWithPar(exit) { case ((out, err), code) =>
          Output(code, out, err)
        }
        write.either
          .zipWithPar(output)((_, _))
          .flatMap { case (written, result) =>
            // A failing launcher can exit before it reads stdin; prefer its bounded diagnostics in that case.
            (if result.exitCode == 0 then ZIO.fromEither(written) else ZIO.unit).as(result)
          }
          .timeoutFail(new IllegalStateException("BloodCode launcher timed out"))(timeout)
      }
  }

  private def read(stream: InputStream, label: String, limit: Int): Array[Byte] = {
    try {
      val bytes = new ByteArrayOutputStream()
      val buffer = new Array[Byte](8192)
      var count = stream.read(buffer)
      while count != -1 do {
        if count > limit - bytes.size() then
          throw new IllegalStateException(s"BloodCode launcher $label exceeded $limit bytes")
        bytes.write(buffer, 0, count)
        count = stream.read(buffer)
      }
      bytes.toByteArray
    } finally stream.close()
  }

  private final class Child(val process: Process) {
    private val stopped = new AtomicBoolean(false)

    // Java pipe reads/writes may not respond to thread interruption. Kill the tree to unblock them. Let an ordinary
    // launcher reap killed children before forcing the leader, but never wait indefinitely for its cooperation.
    val stop: UIO[Unit] = ZIO.attemptBlocking {
      if stopped.compareAndSet(false, true) && process.isAlive then {
        val handle = process.toHandle
        val descendants = handle.descendants()
        try descendants.iterator().asScala.toVector.reverseIterator.foreach(_.destroyForcibly())
        finally descendants.close()
        if !process.waitFor(200, TimeUnit.MILLISECONDS) then {
          handle.destroyForcibly()
          process.waitFor(200, TimeUnit.MILLISECONDS)
        }
      }
    }.ignore
  }
}
