package fmgp.yallmo.tool

import fmgp.yallmo.fs.{FileSystem, FsError, FsRead, FsWrite}
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.ExternalFunctionCall
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.{PosixFileAttributeView, PosixFilePermissions}
import munit.ZSuite
import scala.jdk.CollectionConverters.*
import zio.*

final class LocalWorkspaceFilesSuite extends ZSuite {
  testZ("a coding cwd permits relative, parent and absolute paths and creates missing parents only on write") {
    withDirectories { (cwd, other) =>
      val files = LocalWorkspaceFiles.at(cwd)
      val absolute = other.resolve("nested/note.txt").toString
      for {
        _ <- write(files, "docs/guide.txt", "héllo")
        _ <- write(files, "../other/nested/note.txt", "outside")
        relative <- read(files, "./docs/guide.txt")
        outside <- read(files, absolute)
        _ <- write(files, absolute, "")
        empty <- read(files, "../other/nested/note.txt")
        missing <- edit(files, "absent/child", "no").either
      } yield {
        assertEquals(relative, "héllo")
        assertEquals(outside, "outside")
        assertEquals(empty, "")
        assertEquals(missing, Left(FsError.NotFound("absent/child")))
        assert(!Files.exists(cwd.resolve("absent")))
      }
    }
  }

  testZ("resolveCwd validates an existing searchable directory without mutating the original selection") {
    withDirectories { (cwd, other) =>
      val original = LocalWorkspaceFiles.at(cwd)
      for {
        _ <- write(original, "note", "original")
        parent <- LocalWorkspaceFiles.resolveCwd(cwd, "..")
        relative <- LocalWorkspaceFiles.resolveCwd(cwd, "../other")
        absolute <- LocalWorkspaceFiles.resolveCwd(cwd, other.toString)
        _ <- write(LocalWorkspaceFiles.at(relative), "note", "selected")
        unchanged <- read(original, "note")
        _ <- ZIO.foreachDiscard(List("", "missing", "note", "invalid\u0000path")) { path =>
          LocalWorkspaceFiles.resolveCwd(cwd, path).either.map(result => assert(result.isLeft, path))
        }
        failed <- write(LocalWorkspaceFiles.at(cwd.resolve("missing")), "new", "no").either
      } yield {
        assertEquals(parent, cwd.getParent)
        assertEquals(relative, other)
        assertEquals(absolute, other)
        assertEquals(unchanged, "original")
        assert(failed.isLeft)
        assert(!Files.exists(cwd.resolve("missing")))
      }
    }
  }

  testZ("one coding capture follows a symlink once, even if it is retargeted during the callback") {
    withDirectories { (cwd, other) =>
      val files = LocalWorkspaceFiles.at(cwd)
      val link = cwd.resolve("link")
      val target = other.resolve("target")
      for {
        _ <- ZIO.attemptBlocking {
          Files.writeString(target, "before")
          Files.writeString(other.resolve("second"), "unrelated")
          Files.createSymbolicLink(link, target)
        }
        _ <- files.withFile("link") { file =>
          for {
            prefix <- file.readBytes.take(1).runCollect
            _ = assertEquals(prefix, bytes("b"))
            _ <- ZIO.attemptBlocking {
              Files.delete(link)
              Files.createSymbolicLink(link, other.resolve("second"))
            }.orDie
            _ <- file.replace(bytes("after"), createParents = false)
          } yield ()
        }
      } yield {
        assertEquals(Files.readString(target), "after")
        assertEquals(Files.readString(link), "unrelated")
        assert(Files.isSymbolicLink(link))
      }
    }
  }

  testZ("staged replacement preserves POSIX permissions and does not truncate hard-linked originals") {
    withDirectories { (root, _) =>
      val target = root.resolve("script")
      val previous = root.resolve("previous")
      val permissions = PosixFilePermissions.fromString("rwxr-x---")
      for {
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), Some(fs))
        _ <- write(files, "script", "before")
        posix <- ZIO.attemptBlocking {
          Files.createLink(previous, target)
          val supported = Files.getFileAttributeView(target, classOf[PosixFileAttributeView]) != null
          if supported then Files.setPosixFilePermissions(target, permissions)
          supported
        }
        _ <- edit(files, "script", "after")
        entries <- fs.list(".")
      } yield {
        assertEquals(Files.readString(target), "after")
        assertEquals(Files.readString(previous), "before")
        if posix then assertEquals(Files.getPosixFilePermissions(target), permissions)
        assertEquals(entries, Chunk("previous", "script"))
      }
    }
  }

  testZ("rooted paths reject absolute paths, traversal and links before creating parents or changing files") {
    withDirectories { (root, other) =>
      val secret = other.resolve("secret")
      for {
        _ <- ZIO.attemptBlocking {
          Files.writeString(secret, "private")
          Files.createSymbolicLink(root.resolve("link"), secret)
          Files.createSymbolicLink(root.resolve("dir"), other)
          Files.createSymbolicLink(root.resolve("dangling"), other.resolve("absent"))
        }
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), Some(fs))
        _ <- ZIO.foreachDiscard(
          List("", "a/../secret", "../other/secret", secret.toString, "link", "dir/secret", "dangling")
        ) { path =>
          for {
            get <- read(files, path).either
            put <- write(files, path, "no").either
            change <- edit(files, path, "no").either
          } yield assert(List(get, put, change).forall(_.left.exists(_.isInstanceOf[FsError.InvalidPath])), path)
        }
        nested <- write(files, "dir/new/child", "no").either
      } yield {
        assert(nested.isLeft)
        assertEquals(Files.readString(secret), "private")
        assert(!Files.exists(other.resolve("new")))
        assert(!Files.exists(other.resolve("absent")))
        assert(!Files.exists(root.resolve("a")))
      }
    }
  }

  testZ("an edit rechecks the private root after the read and rejects a symlink substitution") {
    withDirectories { (root, other) =>
      val saved = root.resolveSibling("saved")
      for {
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), Some(fs))
        _ <- write(files, "note", "before")
        result <- files
          .withFile("note") { file =>
            for {
              _ <- file.readBytes.runDrain
              _ <- ZIO.attemptBlocking {
                Files.writeString(other.resolve("note"), "unrelated")
                Files.move(root, saved)
                Files.createSymbolicLink(root, other)
              }.orDie
              _ <- file.replace(bytes("no"), createParents = false)
            } yield ()
          }
          .either
      } yield {
        assert(result.left.exists(_.isInstanceOf[FsError.InvalidPath]))
        assertEquals(Files.readString(other.resolve("note")), "unrelated")
        assertEquals(Files.readString(saved.resolve("note")), "before")
      }
    }
  }

  testZ("explicit access modes cannot be recovered by casting a read or write capability") {
    withDirectories { (root, _) =>
      for {
        fs <- FileSystem.open(root.toString)
        reader = LocalWorkspaceFiles.rooted(Some(fs), None)
        writer = LocalWorkspaceFiles.rooted(None, Some(fs))
        _ <- write(writer, "nested/file", "before")
        get <- read(writer, "nested/file").either
        put <- write(reader, "missing/file", "no").either
        editRead <- edit(reader, "nested/file", "no").either
        editWrite <- edit(writer, "nested/file", "no").either
        content <- read(reader, "nested/file")
      } yield {
        assert(get.isLeft && put.isLeft && editRead.isLeft && editWrite.isLeft)
        assert(!Files.exists(root.resolve("missing")))
        assertEquals(content, "before")
      }
    }
  }

  testZ("edits require the same explicitly granted filesystem; custom reads work but unsafe writes fail closed") {
    withDirectories { (root, other) =>
      for {
        fs <- FileSystem.open(root.toString)
        second <- FileSystem.open(other.toString)
        customRead = new FsRead { export fs.{readBytes, list} }
        customWrite = new FsWrite {
          export fs.{createDirectories, deleteDirectory, deleteFile, move, openUtf8Writer, writeBytes}
        }
        split = LocalWorkspaceFiles.rooted(Some(fs), Some(second))
        custom = LocalWorkspaceFiles.rooted(Some(customRead), Some(customWrite))
        _ <- write(LocalWorkspaceFiles.at(root), "file", "one")
        _ <- write(split, "file", "two")
        original <- read(custom, "file")
        invalid <- edit(split, "file", "no").either
        unsafe <- write(custom, "file", "no").either
        unsafeEdit <- edit(custom, "file", "no").either
      } yield {
        assertEquals(original, "one")
        assert(invalid.isLeft && unsafe.isLeft && unsafeEdit.isLeft)
        assertEquals(Files.readString(root.resolve("file")), "one")
        assertEquals(Files.readString(other.resolve("file")), "two")
      }
    }
  }

  testZ("read-only rooted tools list directories and map invalid file access to tool failures") {
    withDirectories { (root, other) =>
      def invoke(files: WorkspaceFiles, tool: WorkspaceFileTool[?, ?], path: String) =
        tool
          .execute(ExternalFunctionCall(tool.definition.name, ujson.Obj("path" -> path).render()))
          .provideEnvironment(ZEnvironment(files))
          .map(_.text)
      val readTool = new ReadTool
      val ls = new LsTool
      for {
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), None)
        _ <- ZIO.attemptBlocking {
          Files.createDirectory(root.resolve("src"))
          Files.writeString(root.resolve(".config"), "hello")
        }
        entries <- invoke(files, ls, ".")
        empty <- invoke(files, ls, "src")
        content <- invoke(files, readTool, ".config")
        missing <- invoke(files, readTool, "missing").either
        _ <- ZIO.attemptBlocking {
          Files.write(root.resolve("invalid.txt"), Array[Byte](0xc3.toByte, 0x28.toByte))
          Files.createSymbolicLink(root.resolve("escape"), other)
        }
        _ <- ZIO.foreachDiscard(List(ls, readTool)) { tool =>
          val wrongType = if tool == ls then List(".config") else List(".", "invalid.txt")
          ZIO.foreachDiscard(List("..", other.toString, "escape") ++ wrongType) { path =>
            invoke(files, tool, path).either.map(result =>
              assert(result.left.exists(_.isInstanceOf[YallmoError.ToolExecutionFailed]), path)
            )
          }
        }
      } yield {
        assertEquals(entries, ".config\nsrc/")
        assertEquals(empty, "(empty directory)")
        assertEquals(content, "hello")
        assert(missing.left.exists(_.getMessage.contains("NotFound")))
      }
    }
  }

  testZ("EditTool validates every match before a concrete rooted file is replaced") {
    withDirectories { (root, _) =>
      val tool = new EditTool
      def call(second: String) = ExternalFunctionCall(
        tool.definition.name,
        s"""{"path":"file","edits":[{"oldText":"one","newText":"1"},{"oldText":"$second","newText":"2"}]}"""
      )
      for {
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), Some(fs))
        _ <- write(files, "file", "one two")
        failed <- tool.execute(call("missing")).provideEnvironment(ZEnvironment(files)).either
        unchanged <- read(files, "file")
        _ <- tool.execute(call("two")).provideEnvironment(ZEnvironment(files))
        changed <- read(files, "file")
        entries <- fs.list(".")
      } yield {
        assert(failed.isLeft)
        assertEquals(unchanged, "one two")
        assertEquals(changed, "1 2")
        assertEquals(entries, Chunk("file"))
      }
    }
  }

  testZ("missing edits, directories and non-directory parents fail without leaving staging files") {
    withDirectories { (root, _) =>
      for {
        fs <- FileSystem.open(root.toString)
        files = LocalWorkspaceFiles.rooted(Some(fs), Some(fs))
        _ <- write(files, "dir/file", "before")
        _ <- ZIO.foreachDiscard(List(files, LocalWorkspaceFiles.at(root))) { adapter =>
          for {
            missing <- edit(adapter, "dir/missing", "no").either
            directory <- write(adapter, "dir", "no").either
            child <- write(adapter, "dir/file/child", "no").either
            readDirectory <- read(adapter, "dir").either
          } yield {
            assertEquals(missing, Left(FsError.NotFound("dir/missing")))
            assert(directory.isLeft && child.isLeft && readDirectory.isLeft)
          }
        }
        entries <- fs.list(".")
        children <- fs.list("dir")
      } yield {
        assertEquals(Files.readString(root.resolve("dir/file")), "before")
        assertEquals(entries, Chunk("dir"))
        assertEquals(children, Chunk("file"))
      }
    }
  }

  private def bytes(text: String): Chunk[Byte] = Chunk.fromArray(text.getBytes(UTF_8))
  private def read(files: WorkspaceFiles, path: String) =
    files.withFile(path)(_.readBytes.take(1024).runCollect.map(chunk => new String(chunk.toArray, UTF_8)))
  private def write(files: WorkspaceFiles, path: String, text: String) =
    files.withFile(path)(_.replace(bytes(text), createParents = true))
  private def edit(files: WorkspaceFiles, path: String, text: String) =
    files.withFile(path)(_.replace(bytes(text), createParents = false))

  private def withDirectories[E, A](test: (Path, Path) => IO[E, A]): IO[E | Throwable, A] =
    ZIO.acquireReleaseWith(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-local-files-").toRealPath())) { base =>
      ZIO.attemptBlocking {
        val entries = Files.walk(base)
        try entries.iterator().asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete(_))
        finally entries.close()
      }.orDie
    } { base =>
      for {
        cwd <- ZIO.attemptBlocking(Files.createDirectory(base.resolve("cwd")))
        other <- ZIO.attemptBlocking(Files.createDirectory(base.resolve("other")))
        result <- test(cwd, other)
      } yield result
    }
}
