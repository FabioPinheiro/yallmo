package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.MachineId
import fmgp.yallmo.orchestration.ExternalFunctionCall
import fmgp.yallmo.orchestration.config.RemoteTargetConfig
import munit.FunSuite
import zio.*

import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.{Environment, ExitCallback, SshServer}
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.{SftpEventListener, SftpSubsystemFactory}

import java.io.{InputStream, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{CopyOption, Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** An in-process, loopback-only SSH server with disposable keys and directories; no host SSH config is read. */
final class SshWorkspaceSuite extends FunSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(90, "seconds")
  private val machine = MachineId("fixture")

  test("machine cache is lazy, shares transport across cwd and never poisons another invocation's directory") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          cache <- SshWorkspace.cache(Map(fmgp.yallmo.model.MachineId("fixture") -> fixture.target))
          workspace = cache.values.head
          status <- workspace.status
          before <- ZIO.succeed(fixture.connections.get())
          invalid <- workspace.validate(fixture.directory.resolve("absent").toString).either
          results <- ZIO.foreachPar(List(fixture.directory.toString, "/tmp"))(cwd =>
            workspace.at(cwd).execute("pwd", 2.seconds, 1024).map(output => cwd -> output.output.trim)
          )
          again <- workspace.at(fixture.directory.toString).execute("pwd", 2.seconds, 1024)
        } yield {
          assertEquals(status, SshWorkspace.TransportState.Disconnected)
          assertEquals(before, 0)
          assertEquals(invalid, Left(SshWorkspace.Failure.Directory))
          assert(results.forall((cwd, output) => cwd == output))
          assertEquals(again.output.trim, fixture.directory.toString)
          assertEquals(fixture.connections.get(), 1)
        }
      })
    }
  }

  test("connection logs identify the machine and each readiness attempt, but status and reuse stay quiet") {
    withServer { fixture =>
      fixture.dropValidations.set(2)
      val (_, logs) = withLogs {
        for {
          cache <- SshWorkspace.cache(Map(fmgp.yallmo.model.MachineId("fixture") -> fixture.target))
          workspace = cache.values.head
          _ <- workspace.status
          _ <- workspace.validate(fixture.directory.toString)
          _ <- workspace.status
          _ <- workspace.execute("printf secret-command", 2.seconds, 1024)
        } yield ()
      }
      assertEquals(logs.count(_.contains("SSH connection attempt started")), 3)
      assertEquals(logs.count(_.contains("SSH connection attempt failed")), 2)
      assertEquals(logs.count(_.contains("SSH connection established and authenticated")), 1)
      assert(logs.forall(_.contains("ssh.target=fixture")))
      assert(!logs.exists(_.contains(fixture.target.host)))
      assert(!logs.exists(_.contains(fixture.root.toString)))
      assert(!logs.exists(_.contains("secret-command")))
    }
  }

  test("connection failures log sanitized reasons without exposing credential paths or retrying permanent failures") {
    withServer { fixture =>
      val targets = List(
        fixture.target.copy(user = "rejected") -> SshWorkspace.Failure.Authentication,
        fixture.target.copy(knownHosts = Some(fixture.emptyKnownHosts.toString)) -> SshWorkspace.Failure.HostKey,
        fixture.target.copy(privateKey = Some(fixture.root.resolve("private-missing-key").toString)) ->
          SshWorkspace.Failure.Credentials
      )
      targets.foreach { case (target, expected) =>
        val (result, logs) = withLogs(SshWorkspace.open(machine -> target).unit.either)
        assertEquals(result, Left(expected))
        assertEquals(logs.count(_.contains("SSH connection attempt started")), 1)
        assertEquals(logs.count(_.contains(s"SSH connection attempt failed: ${expected.getMessage}")), 1)
        assert(!logs.exists(_.contains("SSH connection established")))
        assert(
          logs.filter(_.contains("message=\"SSH ")).forall(_.contains("ssh.target=fixture")),
          logs.mkString("\n")
        )
        assert(!logs.exists(_.contains(fixture.root.toString)))
        assert(!logs.exists(_.contains("private-missing-key")))
      }
    }
  }

  test("machine IDs distinguish configured targets with identical connection settings") {
    withServer { fixture =>
      val other = MachineId("other-fixture")
      val (_, logs) = withLogs {
        for {
          cache <- SshWorkspace.cache(Map(machine -> fixture.target, other -> fixture.target))
          _ <- cache(machine).validate(fixture.directory.toString)
          _ <- cache(other).validate(fixture.directory.toString)
        } yield ()
      }
      for id <- List(machine, other) do {
        val lines = logs.filter(_.contains(s"ssh.target=${MachineId.value(id)}"))
        assertEquals(lines.count(_.contains("SSH connection attempt started")), 1)
        assertEquals(lines.count(_.contains("SSH connection established and authenticated")), 1)
      }
      assert(!logs.exists(_.contains(fixture.target.host)))
      assert(!logs.exists(_.contains(fixture.root.toString)))
    }
  }

  test("Bash uses physical traversal for a recorded directory containing a symlink followed by ..") {
    withServer { fixture =>
      val child = Files.createDirectory(fixture.directory.resolve("child"))
      val alias = Files.createSymbolicLink(fixture.root.resolve("alias"), child)
      val cwd = alias.resolve("..").toString
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          resolved <- workspace.resolveCwd("/", cwd)
          output <- workspace.at(cwd).execute("pwd", 2.seconds, 1024)
          _ <- workspace.filesAt(resolved).withFile("note")(_.replace(Chunk.empty, createParents = true))
        } yield {
          assertEquals(resolved, fixture.directory.toString)
          assertEquals(output.output.stripSuffix("\n"), resolved)
          assert(Files.exists(fixture.directory.resolve("note")))
        }
      })
    }
  }

  test("SFTP shares Bash transport, captures POSIX paths and stages a complete edit on one channel") {
    withServer { fixture =>
      val path = "docs/guide ' λ.txt "
      val target = fixture.directory.resolve(path)
      val previous = fixture.root.resolve("previous")
      val permissions = PosixFilePermissions.fromString("rwxr-x---")
      val original = Chunk.fromArray(("héllo" * 20000).getBytes(UTF_8))
      val changed = Chunk.fromArray("changed".getBytes(UTF_8))
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          files = workspace.filesAt(fixture.directory.toString)
          _ <- files.withFile(path)(_.replace(original, createParents = true))
          _ <- ZIO.attemptBlocking {
            Files.createLink(previous, target)
            Files.setPosixFilePermissions(target, permissions)
          }
          before <- ZIO.succeed(fixture.channels.get())
          read <- files.withFile(path) { file =>
            for {
              bytes <- file.readBytes.runCollect
              _ <- file.replace(changed, createParents = false)
            } yield bytes
          }
          after <- ZIO.succeed(fixture.channels.get())
          relative <- workspace
            .filesAt(target.getParent.toString)
            .withFile("../../previous")(_.readBytes.take(1).runCollect)
          absolute <- files.withFile(target.toString)(_.readBytes.runCollect)
          output <- workspace.execute("printf ready", 2.seconds, 1024)
        } yield {
          assertEquals(read, original)
          assertEquals(after - before, 1)
          assertEquals(relative, original.take(1))
          assertEquals(absolute, changed)
          assertEquals(Files.getPosixFilePermissions(target), permissions)
          assertEquals(Chunk.fromArray(Files.readAllBytes(previous)), original)
          assertEquals(output.output, "ready")
          assertEquals(fixture.connections.get(), 1)
        }
      })
    }
  }

  test("SFTP rejects missing cwd, missing edits and non-regular files without creating or replacing them") {
    withServer { fixture =>
      val absent = fixture.directory.resolve("absent")
      val link = Files.createSymbolicLink(fixture.directory.resolve("dangling"), absent)
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          files = workspace.filesAt(fixture.directory.toString)
          badCwd <- workspace.filesAt(absent.toString).withFile("new")(_.replace(Chunk.empty, true)).either
          edit <- files.withFile("absent/file")(_.replace(Chunk.empty, false)).either
          directory <- files.withFile(".")(_.readBytes.runCollect).either
          dangling <- files.withFile("dangling")(_.replace(Chunk.empty, true)).either
        } yield {
          assert(badCwd.isLeft)
          assertEquals(edit, Left(FsError.NotFound("absent/file")))
          assertEquals(directory, Left(FsError.WrongType(".", "regular file")))
          assert(dangling.isLeft)
          assert(Files.isSymbolicLink(link))
          assert(!Files.exists(absent))
        }
      })
    }
  }

  test("failed SFTP rename is sanitized, not retried and removes staging without deleting the original") {
    withServer { fixture =>
      val target = Files.writeString(fixture.directory.resolve("file"), "original")
      val attempts = new AtomicInteger(0)
      fixture.sftp.addSftpEventListener(new SftpEventListener {
        override def moving(
            session: ServerSession,
            source: Path,
            dest: Path,
            options: java.util.Collection[CopyOption]
        ): Unit = {
          attempts.incrementAndGet()
          throw new java.io.IOException(s"private fixture error: $source")
        }
      })
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          files = workspace.filesAt(fixture.directory.toString)
          result <- files.withFile("file")(_.replace(Chunk.empty, createParents = true)).either
          status <- workspace.status
        } yield {
          assert(result.left.exists(error => !error.toString.contains(fixture.root.toString)))
          assertEquals(attempts.get(), 1)
          assertEquals(Files.readString(target), "original")
          assertEquals(fixture.directory.toFile.list().toList, List("file"))
          assertEquals(status, SshWorkspace.TransportState.Ready)
        }
      })
    }
  }

  test("transport loss after SFTP publication reports uncertainty without replaying the callback or rename") {
    withServer { fixture =>
      val moves = new AtomicInteger(0)
      fixture.sftp.addSftpEventListener(new SftpEventListener {
        override def moved(
            session: ServerSession,
            source: Path,
            dest: Path,
            options: java.util.Collection[CopyOption],
            thrown: Throwable
        ): Unit = {
          moves.incrementAndGet()
          session.close(true)
          ()
        }
      })
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          files = workspace.filesAt(fixture.directory.toString)
          callbacks <- Ref.make(0)
          result <- files
            .withFile("file") { file =>
              callbacks
                .update(_ + 1) *> file.replace(Chunk.fromArray("published".getBytes(UTF_8)), createParents = true)
            }
            .either
          calls <- callbacks.get
          next <- files.withFile("file")(_.readBytes.runCollect)
        } yield {
          assert(result.left.exists(_.toString.contains("outcome may be unknown")))
          assertEquals(calls, 1)
          assertEquals(moves.get(), 1)
          assertEquals(new String(next.toArray, UTF_8), "published")
          assertEquals(fixture.connections.get(), 2)
        }
      })
    }
  }

  test("interruption releases only the captured SFTP channel and active use prevents idle expiry") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target, 200.millis)
          files = workspace.filesAt(fixture.directory.toString)
          entered <- Promise.make[Nothing, Unit]
          stalled <- files.withFile("file")(_ => entered.succeed(()) *> ZIO.never).fork
          _ <- entered.await.timeoutFail(new RuntimeException("SFTP callback not entered"))(5.seconds)
          _ <- ZIO.sleep(400.millis)
          _ <- files.withFile("other")(_.replace(Chunk.empty, createParents = true))
          _ <- stalled.interrupt
          _ <- ZIO
            .succeed(fixture.closedChannels.get() == 2)
            .repeat(Schedule.spaced(10.millis).whileInput[Boolean](!_))
            .timeoutFail(new RuntimeException("SFTP channels not closed"))(2.seconds)
          status <- workspace.status
        } yield {
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assertEquals(fixture.connections.get(), 1)
        }
      })
    }
  }

  test("ordinary Bash binds to SSH, preserves quoting, cwd, exit status and fresh shells") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          result <- new BashTool()
            .inWorkspace(workspace)
            .execute(
              ExternalFunctionCall(
                BashToolDefinition.Execute,
                ujson.Obj("command" -> "printf '%s' \"a'b\"; pwd; exit 7").render()
              )
            )
          streams <- workspace.execute("printf stdout; printf stderr >&2", 2.seconds, 1024)
          first <- workspace.execute("export YALLMO_SSH_TEST=changed; cd /", 2.seconds, 1024)
          second <- workspace.execute("printf '%s' \"${YALLMO_SSH_TEST-unset}\"; pwd", 2.seconds, 1024)
        } yield {
          val json = ujson.read(result.text)
          assertEquals(json("exitCode").num.toInt, 7)
          assertEquals(json("timedOut").bool, false)
          assertEquals(json("output").str, "a'b" + fixture.directory.toString + "\n")
          assert(streams.output.contains("stdout"))
          assert(streams.output.contains("stderr"))
          assert(!streams.truncated)
          assertEquals(first.exitCode, 0)
          assertEquals(second.output, "unset" + fixture.directory.toString + "\n")
        }
      })
    }
  }

  test("stdout and stderr drain concurrently beyond one shared retention limit") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          output <- workspace.execute(
            "(head -c 262144 /dev/zero | tr '\\0' x) & (head -c 262144 /dev/zero | tr '\\0' y >&2) & wait",
            5.seconds,
            513
          )
        } yield {
          assertEquals(output.exitCode, 0)
          assertEquals(output.output.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, 513)
          assert(output.truncated)
        }
      })
    }
  }

  test("remote timeout returns bounded command output and a timeout result") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          output <- workspace.execute("printf started; sleep 20", 100.millis, 1024)
        } yield {
          assertEquals(output.output, "started")
          assert(output.timedOut)
          assert(Set(124, 137).contains(output.exitCode))
        }
      })
    }
  }

  test("remote timeout escalates when Bash ignores TERM") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          output <- workspace.execute("trap '' TERM; printf running; while :; do sleep 1; done", 100.millis, 1024)
        } yield {
          assertEquals(output.output, "running")
          assert(output.timedOut)
          assertEquals(output.exitCode, 137)
        }
      })
    }
  }

  test("missing exit status and transport loss are failures, never success or operation replay") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          missing <- workspace.execute("fixture:missing-status", 2.seconds, 1024).either
          dropped <- workspace.execute("fixture:drop", 2.seconds, 1024).either
          next <- workspace.execute("printf recovered", 2.seconds, 1024)
        } yield {
          assertEquals(missing, Left(SshWorkspace.Failure.MissingExitStatus))
          assert(dropped.isLeft)
          assertEquals(next.output, "recovered")
          assertEquals(fixture.commands.asScala.count(_.contains("fixture:drop")), 1)
          assertEquals(fixture.commands.asScala.count(_.contains("fixture:missing-status")), 1)
        }
      })
    }
  }

  test("client deadline bounds a stalled server and does not replay the command") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          result <- workspace.execute("fixture:stall", 1.millis, 1024).either
          next <- workspace.execute("printf after-deadline", 2.seconds, 1024)
        } yield {
          assertEquals(result, Left(SshWorkspace.Failure.ClientDeadline))
          assertEquals(next.output, "after-deadline")
          assertEquals(fixture.commands.asScala.count(_.contains("fixture:stall")), 1)
        }
      })
    }
  }

  test("concurrent calls reuse one connection and active commands prevent idle expiry") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target, 200.millis)
          authenticated <- ZIO.succeed(fixture.authentications.get())
          results <- ZIO.foreachPar(1 to 5)(_ => workspace.execute("sleep 0.4; printf ok", 2.seconds, 1024))
          status <- workspace.status
        } yield {
          assert(results.forall(_.output == "ok"))
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assertEquals(fixture.authentications.get(), authenticated)
        }
      })
    }
  }

  test("interrupting one channel and channel-local failure leave concurrent commands and transport intact") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          authenticated <- ZIO.succeed(fixture.authentications.get())
          stalled <- workspace.execute("fixture:stall", 20.seconds, 1024).fork
          survivor <- workspace.execute("sleep 1; printf survivor-once", 5.seconds, 1024).fork
          _ <- ZIO
            .succeed(fixture.commands.asScala.count(_.contains("exec timeout")) == 2)
            .repeat(Schedule.spaced(10.millis).whileInput[Boolean](!_))
          _ <- stalled.interrupt
          missing <- workspace.execute("fixture:missing-status", 2.seconds, 1024).either
          output <- survivor.join
          status <- workspace.status
        } yield {
          assertEquals(missing, Left(SshWorkspace.Failure.MissingExitStatus))
          assertEquals(output.output, "survivor-once")
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assertEquals(fixture.authentications.get(), authenticated)
          assertEquals(fixture.commands.asScala.count(_.contains("printf survivor-once")), 1)
        }
      })
    }
  }

  test("quiet commands longer than handshake timeout retain the authenticated transport") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          authenticated <- ZIO.succeed(fixture.authentications.get())
          output <- workspace.execute("sleep 12; printf quiet", 20.seconds, 1024)
          status <- workspace.status
        } yield {
          assertEquals(output.output, "quiet")
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assertEquals(fixture.authentications.get(), authenticated)
        }
      })
    }
  }

  test("authentication rejection followed by disconnect does not retry readiness") {
    withServer { fixture =>
      fixture.server.getProperties.put("max-auth-requests", Integer.valueOf(1))
      val result = run(ZIO.scoped(SshWorkspace.open(machine -> fixture.target.copy(user = "rejected"))).either)
      assertEquals(result, Left(SshWorkspace.Failure.Authentication))
      assert(fixture.rejections.get() > 0)
      assertEquals(fixture.connections.get(), 1)
    }
  }

  test("idle closes transport only; status never dials; next calls coordinate reconnection") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target, 100.millis)
          authenticated <- ZIO.succeed(fixture.authentications.get())
          _ <- ZIO.sleep(250.millis)
          status <- workspace.status
          unchanged <- ZIO.succeed(fixture.authentications.get())
          results <- ZIO.foreachPar(1 to 4)(_ => workspace.execute("printf reopened", 2.seconds, 1024))
        } yield {
          assertEquals(status, SshWorkspace.TransportState.Disconnected)
          assertEquals(unchanged, authenticated)
          assert(results.forall(_.output == "reopened"))
          assertEquals(fixture.authentications.get(), authenticated * 2)
        }
      })
    }
  }

  test("reconnection revalidates the saved directory and blocks instead of substituting home") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target, 100.millis)
          _ <- ZIO.sleep(250.millis)
          _ <- ZIO.attempt(Files.delete(fixture.directory))
          result <- workspace.execute("printf must-not-run", 2.seconds, 1024).either
          status <- workspace.status
          authenticated <- ZIO.succeed(fixture.authentications.get())
          again <- workspace.execute("printf must-not-run", 2.seconds, 1024).either
        } yield {
          assertEquals(result, Left(SshWorkspace.Failure.Directory))
          assertEquals(again, result)
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assertEquals(fixture.authentications.get(), authenticated)
          assert(!fixture.commands.asScala.exists(_.contains("must-not-run")))
        }
      })
    }
  }

  test("initial directory failure, rejected authentication, unknown and changed keys fail closed") {
    withServer { fixture =>
      val targets = List(
        fixture.target
          .copy(directory = fixture.directory.resolve("missing").toString) -> SshWorkspace.Failure.Directory,
        fixture.target.copy(user = "rejected") -> SshWorkspace.Failure.Authentication,
        fixture.target.copy(knownHosts = Some(fixture.emptyKnownHosts.toString)) -> SshWorkspace.Failure.HostKey,
        fixture.target.copy(knownHosts = Some(fixture.changedKnownHosts.toString)) -> SshWorkspace.Failure.HostKey,
        fixture.target.copy(hostKeyFingerprint = Some("SHA256:" + "A" * 43), knownHosts = None) ->
          SshWorkspace.Failure.HostKey,
        fixture.target.copy(knownHosts = None) -> SshWorkspace.Failure.InvalidTarget,
        fixture.target.copy(sshAgent = Some("/nonexistent/ssh-agent.sock"), privateKey = None) ->
          SshWorkspace.Failure.Credentials,
        fixture.target.copy(privateKey = Some(fixture.root.resolve("missing-key").toString)) ->
          SshWorkspace.Failure.Credentials
      )
      targets.foreach { case (target, expected) =>
        val error = run(ZIO.scoped(SshWorkspace.open(machine -> target)).either).swap.toOption.get
        assertEquals(error, expected)
        assertEquals(error.getCause, null)
        assert(!error.getMessage.contains(fixture.root.toString))
      }
    }
  }

  test("a pinned host-key fingerprint trusts only that exact key") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.pinnedTarget)
          result <- workspace.execute("printf pinned", 2.seconds, 1024)
          wrong <- ZIO.scoped(
            SshWorkspace
              .open(machine -> fixture.pinnedTarget.copy(hostKeyFingerprint = Some("SHA256:" + "A" * 43)))
              .either
          )
        } yield {
          assertEquals(result.output, "pinned")
          assertEquals(wrong, Left(SshWorkspace.Failure.HostKey))
          assertEquals(fixture.fingerprint, SshWorkspace.fingerprint(fixture.hostPublicKey))
        }
      })
    }
  }

  test("an SSH agent identity authenticates without any key file on the server host") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.agentTarget)
          result <- workspace.execute("printf agent", 2500.millis, 1024)
          authenticated <- ZIO.succeed(fixture.authentications.get())
          status <- workspace.status
        } yield {
          assertEquals(result.output, "agent")
          assertEquals(status, SshWorkspace.TransportState.Ready)
          assert(authenticated > 0)
          assert(fixture.agentTarget.isValid)
          assert(fixture.agentTarget.privateKey.isEmpty)
          assertEquals(fixture.agentTarget.toString, "RemoteTargetConfig(<redacted>)")
        }
      })
    }
  }

  test("an unreachable or empty SSH agent fails as a credential error, never as a local fallback") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          missing <- ZIO.scoped(
            SshWorkspace.open(machine -> fixture.agentTarget.copy(sshAgent = Some("/absent/agent.sock"))).either
          )
          empty <- ZIO.scoped(
            SshWorkspace
              .open(machine -> fixture.agentTarget.copy(sshAgent = Some(fixture.emptyAgentSocket.toString)))
              .either
          )
        } yield {
          assertEquals(missing, Left(SshWorkspace.Failure.Credentials))
          assertEquals(empty, Left(SshWorkspace.Failure.Credentials))
        }
      })
    }
  }

  test("transient validation loss retries only readiness, not a user command") {
    withServer { fixture =>
      fixture.dropValidations.set(2)
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          result <- workspace.execute("printf once", 2.seconds, 1024)
        } yield {
          assertEquals(result.output, "once")
          assertEquals(fixture.commands.asScala.count(_.contains("exec timeout")), 1)
          assertEquals(fixture.commands.size(), 6)
        }
      })
    }
  }

  test("scope shutdown closes transport and prevents further use") {
    withServer { fixture =>
      val workspace = run(ZIO.scoped(SshWorkspace.open(machine -> fixture.target)))
      assertEquals(run(workspace.status), SshWorkspace.TransportState.Closed)
      assertEquals(run(workspace.execute("printf closed", 1.second, 1024).either), Left(SshWorkspace.Failure.Closed))
      run(
        ZIO
          .attempt(fixture.server.getActiveSessions.isEmpty)
          .repeat(Schedule.spaced(10.millis).whileInput[Boolean](!_))
          .timeoutFail(new RuntimeException("fixture transport not closed"))(2.seconds)
      )
    }
  }

  test("scope shutdown releases in-flight channels rather than waiting for command completion") {
    withServer { fixture =>
      run(
        ZIO.acquireReleaseWith(Scope.make)(_.close(Exit.unit)) { scope =>
          for {
            workspace <- SshWorkspace.open(machine -> fixture.target).provideEnvironment(ZEnvironment(scope))
            fiber <- workspace.execute("fixture:stall", 20.seconds, 1024).either.fork
            _ <- ZIO
              .succeed(fixture.commands.asScala.exists(_.contains("fixture:stall")))
              .repeat(Schedule.spaced(10.millis).whileInput[Boolean](!_))
            _ <- scope.close(Exit.unit)
            result <- fiber.join.timeoutFail(new RuntimeException("in-flight channel not closed"))(2.seconds)
            status <- workspace.status
          } yield {
            assert(result.isLeft)
            assertEquals(status, SshWorkspace.TransportState.Closed)
            assertEquals(fixture.commands.asScala.count(_.contains("fixture:stall")), 1)
          }
        }
      )
    }
  }

  test("interruption closes channels and rejects invalid commands without dispatch") {
    withServer { fixture =>
      run(ZIO.scoped {
        for {
          workspace <- SshWorkspace.open(machine -> fixture.target)
          fiber <- workspace.execute("fixture:stall", 20.seconds, 1024).fork
          _ <- ZIO
            .succeed(fixture.commands.asScala.exists(_.contains("fixture:stall")))
            .repeat(Schedule.spaced(10.millis).whileInput[Boolean](!_))
          _ <- fiber.interrupt
          next <- workspace.execute("printf after-interruption", 2.seconds, 1024)
          invalid <- workspace.execute("printf invalid", Duration.Zero, 1024).either
        } yield {
          assertEquals(next.output, "after-interruption")
          assertEquals(invalid, Left(SshWorkspace.Failure.InvalidCommand))
          assert(!fixture.commands.asScala.exists(_.contains("printf invalid")))
        }
      })
    }
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }

  private def withLogs[E, A](effect: ZIO[Scope, E, A]): (A, Vector[String]) = {
    val logs = new ConcurrentLinkedQueue[String]()
    val logger = ZLogger.default.map(line => { logs.add(line); () })
    val result = run(ZIO.scoped {
      (Runtime.removeDefaultLoggers >>> Runtime.addLogger(logger)).build *> effect
    })
    (result, logs.asScala.toVector)
  }

  private def withServer(test: Fixture => Unit): Unit = {
    val fixture = new Fixture
    try test(fixture)
    finally fixture.close()
  }

  private final class Fixture extends AutoCloseable {
    val root: Path = Files.createTempDirectory("yallmo-ssh-fixture-")
    val directory: Path = Files.createDirectory(root.resolve("project ' quoted"))
    private val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    private val hostKey = generator.generateKeyPair()
    private val clientKey = generator.generateKeyPair()
    private val privateKey = root.resolve("identity")
    Files.writeString(
      privateKey,
      "-----BEGIN PRIVATE KEY-----\n" + Base64
        .getMimeEncoder(64, "\n".getBytes)
        .encodeToString(clientKey.getPrivate.getEncoded) +
        "\n-----END PRIVATE KEY-----\n"
    )
    Files.setPosixFilePermissions(privateKey, PosixFilePermissions.fromString("rw-------"))

    val connections = new AtomicInteger(0)
    val authentications = new AtomicInteger(0)
    val rejections = new AtomicInteger(0)
    val dropValidations = new AtomicInteger(0)
    val commands = new ConcurrentLinkedQueue[String]()
    val channels = new AtomicInteger(0)
    val closedChannels = new AtomicInteger(0)
    val sftp = new SftpSubsystemFactory()
    sftp.addSftpEventListener(new SftpEventListener {
      override def initialized(session: ServerSession, version: Int): Unit = { channels.incrementAndGet(); () }
      override def destroying(session: ServerSession): Unit = { closedChannels.incrementAndGet(); () }
    })
    val server: SshServer = SshServer.setUpDefaultServer()
    server.setSubsystemFactories(java.util.List.of(sftp))
    server.addSessionListener(new org.apache.sshd.common.session.SessionListener {
      override def sessionCreated(session: org.apache.sshd.common.session.Session): Unit = {
        connections.incrementAndGet()
        ()
      }
    })
    server.setHost("127.0.0.1")
    server.setPort(0)
    server.setKeyPairProvider(KeyPairProvider.wrap(hostKey))
    server.setPublickeyAuthenticator((user, key, _) => {
      val accepted = user == "fixture" && key == clientKey.getPublic
      if accepted then authentications.incrementAndGet()
      else rejections.incrementAndGet()
      accepted
    })
    server.setCommandFactory((channel, command) => {
      commands.add(command)
      val dropValidation = !command.contains("exec timeout") &&
        dropValidations.getAndUpdate(value => math.max(0, value - 1)) > 0
      if command.contains("fixture:") || dropValidation then
        new Command {
          override def setInputStream(input: InputStream): Unit = ()
          override def setOutputStream(output: OutputStream): Unit = ()
          override def setErrorStream(error: OutputStream): Unit = ()
          override def setExitCallback(callback: ExitCallback): Unit = ()
          override def start(session: ChannelSession, environment: Environment): Unit = {
            if command.contains("fixture:missing-status") then { channel.close(false); () }
            else if command.contains("fixture:drop") || dropValidation then { channel.getSession.close(true); () }
          }
          override def destroy(session: ChannelSession): Unit = ()
        }
      else new ProcessShellFactory("/bin/sh", "/bin/sh", "-c", command).createShell(channel)
    })
    server.start()
    private val knownHosts = root.resolve("known_hosts")
    private def hostLine(key: java.security.PublicKey): String =
      s"[127.0.0.1]:${server.getPort} ${PublicKeyEntry.toString(key)}\n"
    Files.writeString(knownHosts, hostLine(hostKey.getPublic))
    val emptyKnownHosts: Path = Files.createFile(root.resolve("empty_known_hosts"))
    val changedKnownHosts: Path = Files.writeString(root.resolve("changed_known_hosts"), hostLine(clientKey.getPublic))
    val target: RemoteTargetConfig = RemoteTargetConfig(
      host = "127.0.0.1",
      user = "fixture",
      directory = directory.toString,
      privateKey = Some(privateKey.toString),
      knownHosts = Some(knownHosts.toString),
      port = server.getPort
    )

    /** The same machine trusted by fingerprint only, and authenticated by an agent instead of a key file. */
    val fingerprint: String = SshWorkspace.fingerprint(hostKey.getPublic)
    lazy val pinnedTarget: RemoteTargetConfig =
      target.copy(knownHosts = None, hostKeyFingerprint = Some(fingerprint))
    lazy val agentTarget: RemoteTargetConfig =
      pinnedTarget.copy(privateKey = None, sshAgent = Some(agentSocket.toString))

    /** Minimal ssh-agent protocol server: lists one RSA identity and signs with the fixture client key. */
    val agentSocket: Path = root.resolve("agent.sock")

    /** A second socket that answers the identity request with an empty list. */
    val emptyAgentSocket: Path = root.resolve("empty-agent.sock")
    val hostPublicKey: java.security.PublicKey = hostKey.getPublic
    private val agentChannel = java.nio.channels.ServerSocketChannel
      .open(java.net.StandardProtocolFamily.UNIX)
      .bind(java.net.UnixDomainSocketAddress.of(agentSocket))
    private val agentThread = new Thread(() => serveAgent(agentChannel, withIdentity = true), "fixture-ssh-agent")
    agentThread.setDaemon(true)
    agentThread.start()
    private val emptyAgentChannel = java.nio.channels.ServerSocketChannel
      .open(java.net.StandardProtocolFamily.UNIX)
      .bind(java.net.UnixDomainSocketAddress.of(emptyAgentSocket))
    private val emptyAgentThread =
      new Thread(() => serveAgent(emptyAgentChannel, withIdentity = false), "fixture-empty-ssh-agent")
    emptyAgentThread.setDaemon(true)
    emptyAgentThread.start()

    private def serveAgent(channel: java.nio.channels.ServerSocketChannel, withIdentity: Boolean): Unit =
      try
        while channel.isOpen do
          val accepted = channel.accept()
          try handleAgentRequest(accepted, withIdentity)
          catch case scala.util.control.NonFatal(_) => ()
          finally accepted.close()
      catch case scala.util.control.NonFatal(_) => ()

    private def handleAgentRequest(channel: java.nio.channels.SocketChannel, withIdentity: Boolean): Unit =
      def read(length: Int): Array[Byte] =
        val buffer = java.nio.ByteBuffer.allocate(length)
        while buffer.hasRemaining do if channel.read(buffer) < 0 then return Array.emptyByteArray
        buffer.array()
      val header = read(4)
      if header.length != 4 then return
      val request = new net.schmizz.sshj.common.Buffer.PlainBuffer(read(java.nio.ByteBuffer.wrap(header).getInt))
      val reply = request.readByte() match
        case 11 => // SSH_AGENTC_REQUEST_IDENTITIES
          val answer = new net.schmizz.sshj.common.Buffer.PlainBuffer().putByte(12.toByte)
          if withIdentity then
            answer
              .putUInt32(1L)
              .putString(
                new net.schmizz.sshj.common.Buffer.PlainBuffer().putPublicKey(clientKey.getPublic).getCompactData
              )
              .putString("fixture")
          else answer.putUInt32(0L)
          answer.getCompactData
        case 13 => // SSH_AGENTC_SIGN_REQUEST
          if !withIdentity then Array[Byte](5.toByte)
          else
            val _ = request.readStringAsBytes()
            val data = request.readStringAsBytes()
            val flags = request.readUInt32AsInt()
            val algorithm = flags match
              case 0x04 => "rsa-sha2-512"
              case 0x02 => "rsa-sha2-256"
              case _    => "ssh-rsa"
            val jca = algorithm match
              case "rsa-sha2-512" => "SHA512withRSA"
              case "rsa-sha2-256" => "SHA256withRSA"
              case _              => "SHA1withRSA"
            val signer = java.security.Signature.getInstance(jca)
            signer.initSign(clientKey.getPrivate)
            signer.update(data)
            new net.schmizz.sshj.common.Buffer.PlainBuffer()
              .putByte(14.toByte)
              .putString(
                new net.schmizz.sshj.common.Buffer.PlainBuffer()
                  .putString(algorithm)
                  .putString(signer.sign())
                  .getCompactData
              )
              .getCompactData
        case _ =>
          Array[Byte](5.toByte)
      val framed = java.nio.ByteBuffer.allocate(4 + reply.length).putInt(reply.length).put(reply).array()
      val remaining = java.nio.ByteBuffer.wrap(framed)
      while remaining.hasRemaining do channel.write(remaining)

    override def close(): Unit = {
      agentChannel.close()
      emptyAgentChannel.close()
      server.stop(true)
      val paths = Files.walk(root)
      try paths.iterator.asScala.toVector.reverse.foreach(Files.deleteIfExists(_))
      finally paths.close()
    }
  }
}
