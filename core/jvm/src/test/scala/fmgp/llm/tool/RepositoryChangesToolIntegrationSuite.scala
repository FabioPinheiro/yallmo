package fmgp.yallmo.tool

import fmgp.yallmo.orchestration.ExternalFunctionCall
import munit.FunSuite
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

final class RepositoryChangesToolIntegrationSuite extends FunSuite {
  test("repository changes separates unstaged and staged diffs in a temporary Git work tree") {
    val repository = Files.createTempDirectory("yallmo-git-tool-")
    val file = repository.resolve("note.txt")

    try {
      git(repository, "init", "--quiet")
      Files.writeString(file, "before\n", UTF_8)
      git(repository, "add", "note.txt")
      git(
        repository,
        "-c",
        "user.name=Yallmo Test",
        "-c",
        "user.email=test@yallmo.local",
        "commit",
        "--quiet",
        "--no-gpg-sign",
        "-m",
        "initial"
      )

      Files.writeString(file, "after\n", UTF_8)
      val tool = new RepositoryChangesTool(repository)
      val unstaged = run(execute(tool, "unstaged"))
      assert(ujson.read(unstaged.text)("output").str.contains("-before"))
      assert(ujson.read(unstaged.text)("output").str.contains("+after"))

      git(repository, "add", "note.txt")
      val staged = run(execute(tool, "staged"))
      assert(ujson.read(staged.text)("output").str.contains("-before"))
      assert(ujson.read(staged.text)("output").str.contains("+after"))
      assertEquals(ujson.read(run(execute(tool, "unstaged")).text)("output").str, "")
    } finally deleteRecursively(repository)
  }

  test("file patches use literal paths relative to the selected workspace and keep staged and unstaged separate") {
    val repository = Files.createTempDirectory("yallmo-git-path-filter-")
    try {
      git(repository, "init", "--quiet")
      git(repository, "config", "--local", "user.name", "Yallmo Test")
      git(repository, "config", "--local", "user.email", "test@yallmo.local")
      git(repository, "config", "--local", "color.diff", "always")
      val subdir = Files.createDirectory(repository.resolve("project"))
      val literal = "[ab] file.txt"
      val optionLike = "--stat"
      val filenames = List(literal, "a file.txt", optionLike)
      filenames.foreach(name => Files.writeString(subdir.resolve(name), "original\n", UTF_8))
      git(repository, "add", "--", "project")
      git(repository, "commit", "--quiet", "--no-gpg-sign", "-m", "initial")
      filenames.foreach(name => Files.writeString(subdir.resolve(name), s"staged $name\n", UTF_8))
      git(repository, "add", "--", "project")
      filenames.foreach(name => Files.writeString(subdir.resolve(name), s"unstaged $name\n", UTF_8))

      val tool = new RepositoryChangesTool(subdir)
      val staged = ujson.read(run(execute(tool, "staged", Some(literal))).text)
      val unstaged = ujson.read(run(execute(tool, "unstaged", Some(literal))).text)
      assert(staged("output").str.contains(s"+staged $literal"))
      assert(!staged("output").str.contains("a file.txt"))
      assert(unstaged("output").str.contains(s"-staged $literal\n+unstaged $literal"))
      assert(!unstaged("output").str.contains("a file.txt"))
      assert(!unstaged("output").str.contains('\u001b'))
      assertEquals(unstaged("truncated").bool, false)
      val optionPatch = ujson.read(run(execute(tool, "unstaged", Some(optionLike))).text)("output").str
      assert(optionPatch.contains(s"+unstaged $optionLike"))
      assert(!optionPatch.contains(s"+unstaged $literal"))
    } finally deleteRecursively(repository)
  }

  test("gitCommit forces a verifiable SSH signature and commits only staged content") {
    val repository = Files.createTempDirectory("yallmo-git-sign-")
    try {
      prepareSigningRepository(repository)
      val key = repository.resolve(".git/test-signing-key")
      command(repository, "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString)
      val allowed = repository.resolve(".git/allowed-signers")
      Files.writeString(allowed, s"test@yallmo.local ${Files.readString(Path.of(s"$key.pub"), UTF_8)}", UTF_8)
      git(repository, "config", "--local", "gpg.ssh.allowedSignersFile", allowed.toString)
      git(repository, "config", "--local", "user.signingKey", key.toString)
      val result = run(commit(repository, ujson.write(ujson.Obj("message" -> "--no-gpg-sign\n\nCommit body"))))
      assertEquals(ujson.read(result.text)("truncated").bool, false)
      git(repository, "verify-commit", "HEAD")
      assertEquals(git(repository, "log", "-1", "--format=%s").trim, "--no-gpg-sign")
      assertEquals(git(repository, "log", "-1", "--format=%b").trim, "Commit body")
      assertEquals(git(repository, "show", "HEAD:note.txt"), "staged\n")
      assertEquals(git(repository, "status", "--porcelain"), " M note.txt\n")
    } finally deleteRecursively(repository)
  }

  test("gitCommit leaves HEAD and the index unchanged when signing fails") {
    val repository = Files.createTempDirectory("yallmo-git-nosign-")
    try {
      prepareSigningRepository(repository)
      git(repository, "config", "--local", "user.signingKey", repository.resolve(".git/missing-key").toString)
      val before = git(repository, "rev-parse", "HEAD")
      val status = git(repository, "status", "--porcelain")
      val failure = run(commit(repository, """{"message":"Must be signed"}""").either)
      assert(failure.left.exists(_.isInstanceOf[fmgp.yallmo.model.YallmoError.ToolExecutionFailed]), clues(failure))
      assertEquals(git(repository, "rev-parse", "HEAD"), before)
      assertEquals(git(repository, "status", "--porcelain"), status)
      assertEquals(git(repository, "show", ":note.txt"), "staged\n")
    } finally deleteRecursively(repository)
  }

  test("gitCommit rejects blank messages and other inputs before touching Git") {
    val invalid = List("{}", """{"message":" "}""", """{"message":"hi","amend":true}""", "{\"message\":\"a\\u0000b\"}")
    invalid.foreach { args =>
      val error = run(commit(Path.of("no-such-workspace"), args).either)
      assert(error.left.exists(_.isInstanceOf[fmgp.yallmo.model.YallmoError.InvalidToolArguments]), clues(error))
    }
  }

  private def prepareSigningRepository(repository: Path): Unit = {
    git(repository, "init", "--quiet")
    git(repository, "config", "--local", "user.name", "Yallmo Test")
    git(repository, "config", "--local", "user.email", "test@yallmo.local")
    git(repository, "config", "--local", "commit.gpgsign", "false")
    git(repository, "config", "--local", "gpg.format", "ssh")
    git(repository, "config", "--local", "gpg.ssh.program", "ssh-keygen")
    git(repository, "config", "--local", "core.hooksPath", repository.resolve(".git/no-hooks").toString)
    val file = repository.resolve("note.txt")
    Files.writeString(file, "original\n", UTF_8)
    git(repository, "add", "note.txt")
    git(repository, "commit", "--quiet", "--no-gpg-sign", "-m", "initial")
    Files.writeString(file, "staged\n", UTF_8)
    git(repository, "add", "note.txt")
    Files.writeString(file, "unstaged\n", UTF_8)
  }

  private def commit(workspace: Path, arguments: String) =
    new GitCommitTool(workspace)
      .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Commit, arguments))
      .provide(GitClient.live)

  private def execute(tool: RepositoryChangesTool, view: String, path: Option[String] = None) = {
    val arguments = ujson.Obj("view" -> view)
    path.foreach(value => arguments("path") = value)
    tool
      .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, ujson.write(arguments)))
      .provide(GitClient.live)
  }

  private def git(workspace: Path, arguments: String*): String =
    command(workspace, (Seq("git", "-C", workspace.toString) ++ arguments)*)

  private def command(workspace: Path, arguments: String*): String = {
    val process = new ProcessBuilder(arguments*)
      .directory(workspace.toFile)
      .redirectErrorStream(true)
      .start()
    val output = new String(process.getInputStream.readAllBytes(), UTF_8)
    assertEquals(process.waitFor(), 0, clues(output))
    output
  }

  private def deleteRecursively(path: Path): Unit =
    if Files.exists(path) then {
      val paths = Files.walk(path)
      try paths.iterator().asScala.toList.reverse.foreach(Files.deleteIfExists)
      finally paths.close()
    }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }
}
