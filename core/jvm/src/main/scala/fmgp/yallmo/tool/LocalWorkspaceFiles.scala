package fmgp.yallmo.tool

import fmgp.yallmo.fs.{FileSystem, FsError, FsRead, FsWrite}
import java.nio.file.{Files, InvalidPathException, LinkOption, NoSuchFileException, NotDirectoryException, Path}
import scala.jdk.CollectionConverters.*
import zio.*
import zio.stream.ZStream

object LocalWorkspaceFiles {

  /** A coding workspace's cwd is a starting directory, not a containment root. Resolve links once, then use the nearest
    * existing directory as the anchor for both reading and staged replacement, including a missing suffix.
    */
  def at(cwd: Path): WorkspaceFiles = new WorkspaceFiles {
    def withFile[A](path: String)(use: WorkspaceFiles.File => IO[FsError, A]): IO[FsError, A] =
      for {
        requested <- resolve(cwd, path)
        (parent, relative) <- local(path)(destination(requested))
        fs <- FileSystem.open(parent.toString).mapError(sanitized(path, _))
        result <- use(new LocalFile(path, relative, Some(fs), Some(fs), Some(parent.resolve(relative))))
      } yield result
  }

  /** Validate a local cwd selection without changing process state or creating directories. */
  def resolveCwd(cwd: Path, path: String): IO[FsError, Path] =
    for {
      requested <- resolve(cwd, path)
      directory <- local(path)(requested.toRealPath())
      isDirectory <- local(path)(Files.isDirectory(directory))
      _ <- ZIO.fail(FsError.WrongType(path, "directory")).unless(isDirectory)
      searchable <- local(path)(Files.isExecutable(directory))
      _ <- ZIO.fail(FsError.IoFailure(path, "Directory is not accessible")).unless(searchable)
    } yield directory

  /** Private capabilities ignore coding cwd changes. Supply each permission explicitly, even when both refer to the
    * same FileSystem. Bind the resulting tools with WorkspaceFunction.localOnly so capture cannot override this root.
    */
  def rooted(read: Option[FsRead], write: Option[FsWrite]): WorkspaceFiles = new WorkspaceFiles {
    def withFile[A](path: String)(use: WorkspaceFiles.File => IO[FsError, A]): IO[FsError, A] =
      for {
        relative <- parse(path)
        _ <- ZIO
          .fail(FsError.InvalidPath(path, "Expected a root-relative path without parent traversal"))
          .when(relative.isAbsolute || relative.iterator().asScala.exists(_.toString == ".."))
        result <- use(new LocalFile(path, path, read, write))
      } yield result
  }

  private final class LocalFile(
      label: String,
      path: String,
      read: Option[FsRead],
      write: Option[FsWrite],
      unrestricted: Option[Path] = None
  ) extends WorkspaceFiles.File {
    def foreachEntry(visit: (String, Boolean) => Unit): IO[FsError, Unit] = unrestricted match {
      case Some(directory) =>
        local(label) {
          scala.util.Using.resource(Files.newDirectoryStream(directory)) { entries =>
            entries.iterator().asScala.foreach(entry => visit(entry.getFileName.toString, Files.isDirectory(entry)))
          }
        }
      case None =>
        read match {
          case Some(fs: FileSystem) => fs.listWithTypes(path).mapError(sanitized(label, _)).map(_.foreach(visit.tupled))
          // Custom FsRead offers names only. Do not probe a host path or enumerate descendants to guess the type.
          case Some(fs) => fs.list(path).mapError(sanitized(label, _)).map(_.foreach(name => visit(name, false)))
          case None     => ZIO.fail(FsError.InvalidArgument("Directory read access is unavailable"))
        }
    }

    def readBytes: ZStream[Any, FsError, Byte] = read match {
      case Some(fs) => fs.readBytes(path).mapError(sanitized(label, _))
      case None     => ZStream.fail(FsError.InvalidArgument("File read access is unavailable"))
    }

    def replace(bytes: Chunk[Byte], createParents: Boolean): IO[FsError, Unit] = write match {
      case Some(fs: FileSystem) if createParents || read.exists(_ eq fs) =>
        fs.replaceFile(path, bytes, createParents).mapError(sanitized(label, _))
      case Some(_: FileSystem) =>
        ZIO.fail(FsError.InvalidArgument("Edit requires read and write on the same filesystem"))
      case Some(_) => ZIO.fail(FsError.InvalidArgument("This filesystem cannot safely replace files"))
      case None    => ZIO.fail(FsError.InvalidArgument("File write access is unavailable"))
    }
  }

  private def parse(path: String): IO[FsError, Path] =
    if path.isEmpty then ZIO.fail(FsError.InvalidPath(path, "Path must not be empty"))
    else local(path)(Path.of(path))

  private def resolve(cwd: Path, path: String): IO[FsError, Path] =
    for {
      name <- parse(path)
      target <- if name.isAbsolute then ZIO.succeed(name) else local(path)(cwd.toRealPath().resolve(name))
    } yield target

  private def destination(requested: Path): (Path, String) = {
    var existing = requested
    while existing.getParent != null && Files.notExists(existing, LinkOption.NOFOLLOW_LINKS) do
      existing = existing.getParent
    val real = existing.toRealPath()
    if existing != requested then (real, requested.subpath(existing.getNameCount, requested.getNameCount).toString)
    else if real.getParent == null then (real, ".")
    else (real.getParent, real.getFileName.toString)
  }

  private def local[A](path: String)(operation: => A): IO[FsError, A] =
    ZIO.attemptBlocking(operation).mapError {
      case _: InvalidPathException  => FsError.InvalidPath(path, "Invalid local path")
      case _: NoSuchFileException   => FsError.NotFound(path)
      case _: NotDirectoryException => FsError.WrongType(path, "directory")
      case _                        => FsError.IoFailure(path, "Local filesystem operation failed")
    }

  // NIO failures can contain the configured private root or the name of a staging file.
  private def sanitized(path: String, error: FsError): FsError = error match {
    case FsError.InvalidPath(_, reason) => FsError.InvalidPath(path, reason)
    case FsError.NotFound(_)            => FsError.NotFound(path)
    case FsError.WrongType(_, expected) => FsError.WrongType(path, expected)
    case FsError.AlreadyExists(_)       => FsError.AlreadyExists(path)
    case FsError.IoFailure(_, _)        => FsError.IoFailure(path, "Local filesystem operation failed")
    case other                          => other
  }
}
