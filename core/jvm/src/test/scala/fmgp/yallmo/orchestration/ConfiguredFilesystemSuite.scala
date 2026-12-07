package fmgp.yallmo.orchestration

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import fmgp.yallmo.model.{AgentId, YallmoError}
import fmgp.yallmo.orchestration.config.{AgentConfig, Config, ConfigFile, ConfigService, FileSystemConfig}
import munit.FunSuite
import zio.{Config as _, *}
import zio.http.Client
import zio.json.*

final class ConfiguredFilesystemSuite extends FunSuite {
  private val id = AgentId("rooted-echo")

  private def definition(root: Path): AgentConfig =
    AgentConfig("EchoAgent", filesystem = Some(FileSystemConfig(root.toString)))

  private def catalog(config: Config): AgentCatalog[Any] =
    run(AgentCatalog.make(ConfigService.fixed(config)).provide(Client.default))

  test("configuration constructs cached agents with independently bound roots") {
    withWorkspace { root =>
      val otherRoot = Files.createDirectory(root.resolveSibling("other"))
      val otherId = AgentId("other-echo")
      Files.writeString(root.resolve("notes.txt"), "first")
      Files.writeString(otherRoot.resolve("notes.txt"), "second")
      val config = Config(agents = Map(id -> definition(root), otherId -> definition(otherRoot)))
      val path = root.resolveSibling("agents.json")
      Files.writeString(path, config.toJson)
      val instances = catalog(run(ConfigFile.loadOrInitialize(path)))
      val agent = run(instances.resolve(id))
      val cached = run(instances.resolve(id))
      val other = run(instances.resolve(otherId))
      assert(agent eq cached)
      assert(agent.filesystem.get eq cached.filesystem.get)
      assertEquals(run(agent.filesystem.get.readUtf8("notes.txt")), "first")
      assertEquals(run(other.filesystem.get.readUtf8("notes.txt")), "second")
    }
  }

  test("configured roots resolve symlinks in the root or its ancestors, including relative paths") {
    withWorkspace { root =>
      Files.writeString(root.resolve("notes.txt"), "workspace")
      val rootLink = Files.createSymbolicLink(root.resolveSibling("root-link"), root)
      val parentLink = Files.createSymbolicLink(root.resolveSibling("parent-link"), root.getParent)
      val relative = Path.of("").toAbsolutePath.relativize(rootLink)
      for path <- List(rootLink, parentLink.resolve(root.getFileName), relative) do {
        val instances = catalog(Config(agents = Map(id -> definition(path))))
        val agent = run(instances.resolve(id))
        assert(run(instances.resolve(id)) eq agent)
        assertEquals(run(agent.filesystem.get.readUtf8("notes.txt")), "workspace")
      }
    }
  }

  test("a configured symlink is resolved once and retargeting it does not redirect an initialized agent") {
    withWorkspace { root =>
      val otherRoot = Files.createDirectory(root.resolveSibling("other"))
      Files.writeString(root.resolve("notes.txt"), "original")
      Files.writeString(otherRoot.resolve("notes.txt"), "other")
      val link = Files.createSymbolicLink(root.resolveSibling("root-link"), root)
      val instances = catalog(Config(agents = Map(id -> definition(link))))
      val agent = run(instances.resolve(id))
      Files.delete(link)
      Files.createSymbolicLink(link, otherRoot)
      assert(run(instances.resolve(id)) eq agent)
      assertEquals(run(agent.filesystem.get.readUtf8("notes.txt")), "original")
    }
  }

  test("resolving a configured root does not permit symbolic links inside the workspace") {
    withWorkspace { root =>
      val target = Files.writeString(root.resolveSibling("outside.txt"), "unchanged")
      Files.createSymbolicLink(root.resolve("inside-link"), target)
      val link = Files.createSymbolicLink(root.resolveSibling("root-link"), root)
      val instances = catalog(Config(agents = Map(id -> definition(link))))
      val agent = run(instances.resolve(id))
      val result = run(agent.filesystem.get.readUtf8("inside-link").either)
      assert(result.isLeft)
      assertEquals(Files.readString(target), "unchanged")
    }
  }

  test("configured filesystems reject blank, invalid, missing, non-directory and dangling roots") {
    withWorkspace { root =>
      val missing = root.resolve("missing")
      val file = Files.writeString(root.resolve("file.txt"), "not a directory")
      val dangling = Files.createSymbolicLink(root.resolveSibling("dangling"), missing)
      val invalid = List("", " ", "invalid\u0000root", missing.toString, file.toString, dangling.toString)
      invalid.foreach { path =>
        val config = Config(agents = Map(id -> AgentConfig("EchoAgent", filesystem = Some(FileSystemConfig(path)))))
        val result = run(catalog(config).resolve(id).either)
        result match {
          case Left(_: YallmoError.InvalidConfig) => ()
          case other                              => fail(s"Expected a configuration failure, got $other")
        }
      }
      assert(!Files.exists(missing))
    }
  }

  private def withWorkspace(test: Path => Unit): Unit = {
    val parent = Files.createTempDirectory("yallmo-configured-filesystem-").toRealPath()
    val root = Files.createDirectory(parent.resolve("workspace"))
    try test(root)
    finally {
      val paths = Files.walk(parent)
      try paths.iterator().asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete(_))
      finally paths.close()
    }
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
