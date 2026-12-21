package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import net.schmizz.sshj.sftp.{
  FileAttributes,
  FileMode,
  OpenMode,
  RemoteResourceFilter,
  RenameFlags,
  Response,
  SFTPClient,
  SFTPEngine,
  SFTPException
}
import java.util.{EnumSet, UUID}
import scala.util.Using
import zio.*
import zio.stream.ZStream

private[tool] object SftpWorkspaceFiles {
  private val ChunkSize = 32 * 1024

  def withFile[A](client: SSHClient, cwd: String, path: String)(
      use: WorkspaceFiles.File => IO[FsError, A]
  ): IO[FsError, A] =
    ZIO.scoped {
      for {
        // Own the session before requesting SFTP: SSHJ's convenience constructor can fail before returning a client.
        session <- ZIO.acquireRelease(remote(path)(client.startSession()))(close)
        engine <- ZIO.acquireRelease(remote(path) {
          new SFTPEngine(new SessionFactory {
            def startSession() = session
            def getRemoteSocketAddress() = client.getRemoteSocketAddress
          })
        })(close)
        // INIT reads a packet directly, before SSHJ's per-request timeouts take effect.
        sftp <- remote(path) {
          engine.setTimeoutMs(10000)
          new SFTPClient(engine.init())
        }.timeoutFail(FsError.IoFailure(path, "SFTP initialization timed out"))(10.seconds)
        directory <- remote(path)(sftp.stat(cwd).getType)
        _ <- ZIO
          .fail(FsError.InvalidArgument("SSH directory is unavailable"))
          .unless(directory == FileMode.Type.DIRECTORY)
        requested = if path.startsWith("/") then path else join(cwd, path)
        target <- destination(sftp, path, requested, Nil)
        result <- use(new RemoteFile(sftp, path, target))
      } yield result
    }

  // REALPATH need not work on missing paths. Resolve the closest existing ancestor on the server, without parsing a
  // host Path or collapsing '..' across symlinks. Never treat a dangling link as a missing file to be created.
  private def destination(sftp: SFTPClient, label: String, path: String, missing: List[String]): IO[FsError, String] =
    attributes(sftp, label, path).flatMap {
      case Some(attrs) =>
        for {
          kind <-
            if attrs.getType == FileMode.Type.SYMLINK then remote(label)(sftp.stat(path).getType)
            else ZIO.succeed(attrs.getType)
          _ <- ZIO.fail(FsError.WrongType(label, "directory")).when(missing.nonEmpty && kind != FileMode.Type.DIRECTORY)
          real <- remote(label) {
            // Some servers trim REALPATH arguments. Preserve the literal basename, including trailing whitespace.
            if kind == FileMode.Type.DIRECTORY then sftp.canonicalize(join(path, "."))
            else if attrs.getType == FileMode.Type.SYMLINK then sftp.canonicalize(path)
            else join(sftp.canonicalize(join(parent(path), ".")), basename(path))
          }
          _ <- ZIO.fail(FsError.InvalidPath(label, "Expected an absolute remote path")).unless(real.startsWith("/"))
        } yield missing.foldLeft(real)(join)
      case None =>
        val name = basename(path)
        if name.isEmpty || name == "." || name == ".." then ZIO.fail(FsError.NotFound(label))
        else destination(sftp, label, parent(path), name :: missing)
    }

  private def join(directory: String, name: String): String = directory.stripSuffix("/") + "/" + name
  private def parent(path: String): String = path.substring(0, path.lastIndexOf('/').max(1))
  private def basename(path: String): String = path.substring(path.lastIndexOf('/') + 1)

  private def attributes(sftp: SFTPClient, label: String, path: String): IO[FsError, Option[FileAttributes]] =
    remote(label)(sftp.lstat(path)).asSome.catchSome { case FsError.NotFound(_) => ZIO.none }

  private final class RemoteFile(sftp: SFTPClient, label: String, target: String) extends WorkspaceFiles.File {
    def foreachEntry(visit: (String, Boolean) => Unit): IO[FsError, Unit] = remote(label) {
      // SSHJ scans one directory page at a time; don't accumulate an additional List of accepted entries.
      val collect: RemoteResourceFilter = entry => {
        visit(entry.getName, entry.isDirectory)
        false
      }
      sftp.ls(target, collect)
      ()
    }

    private def regular(allowMissing: Boolean): IO[FsError, Option[FileAttributes]] =
      attributes(sftp, label, target).flatMap {
        case None if !allowMissing                                 => ZIO.fail(FsError.NotFound(label))
        case Some(attrs) if attrs.getType != FileMode.Type.REGULAR => ZIO.fail(FsError.WrongType(label, "regular file"))
        case existing                                              => ZIO.succeed(existing)
      }

    def readBytes: ZStream[Any, FsError, Byte] = ZStream.unwrapScoped {
      for {
        _ <- regular(allowMissing = false)
        file <- ZIO.acquireRelease(remote(label)(sftp.open(target)))(close)
      } yield ZStream.unfoldChunkZIO(0L) { offset =>
        remote(label) {
          val buffer = new Array[Byte](ChunkSize)
          val count = file.read(offset, buffer, 0, buffer.length)
          if count == 0 then throw new java.io.IOException("Empty SFTP data packet")
          Option.when(count > 0)((Chunk.fromArray(buffer).take(count), offset + count))
        }
      }
    }

    def replace(bytes: Chunk[Byte], createParents: Boolean): IO[FsError, Unit] =
      for {
        existing <- regular(allowMissing = createParents)
        directory = parent(target)
        _ <- existing match {
          case None => remote(label)(sftp.mkdirs(directory))
          // Check write permission without creating or truncating the original.
          case Some(_) => remote(label)(sftp.open(target, EnumSet.of(OpenMode.WRITE)).close())
        }
        temp <- ZIO.succeed(join(directory, s".yallmo-${UUID.randomUUID()}.tmp"))
        _ <- ZIO.acquireReleaseExitWith(remote(label) {
          val privateMode = new FileAttributes.Builder().withPermissions(0x180).build() // 0600
          sftp.open(temp, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), privateMode)
        })((_, exit) => ZIO.when(exit.isFailure)(remote(label)(sftp.rm(temp)).ignore).unit) { staged =>
          remote(label) {
            Using.resource(staged) { file =>
              var offset = 0L
              bytes.grouped(ChunkSize).foreach { chunk =>
                file.write(offset, chunk.toArray, 0, chunk.length)
                offset += chunk.length
              }
              existing.foreach { attrs =>
                val mode = attrs.getMode.getPermissionsMask & 0x1ff // ordinary rwx bits only
                file.setAttributes(new FileAttributes.Builder().withPermissions(mode).build())
              }
            }
          } *> remote(label) {
            // SSHJ v3 requires posix-rename@openssh.com for atomic overwrite. Never emulate it with delete + rename.
            if existing.isDefined then sftp.rename(temp, target, EnumSet.of(RenameFlags.ATOMIC, RenameFlags.OVERWRITE))
            else sftp.rename(temp, target)
          }.mapError(_ => FsError.IoFailure(label, "SFTP rename failed; remote outcome may be unknown; not replayed"))
        }
      } yield ()
  }

  private def remote[A](path: String)(operation: => A): IO[FsError, A] =
    ZIO.attemptBlockingInterrupt(operation).mapError {
      case error: SFTPException
          if error.getStatusCode == Response.StatusCode.NO_SUCH_FILE ||
            error.getStatusCode == Response.StatusCode.NO_SUCH_PATH =>
        FsError.NotFound(path)
      case _ => FsError.IoFailure(path, "SFTP operation failed")
    }

  private def close(resource: AutoCloseable): UIO[Unit] = ZIO.attemptBlocking(resource.close()).ignore
}
