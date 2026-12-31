package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.scalamode.ScalamodeToolDefinition
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor

import fmgp.yallmo.tool.*
import fmgp.yallmo.tool.FilesystemWriteToolDefinition.{Edit, EditArguments, Replacement}

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, ProviderContinuation, ProviderId}
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import zio.*
final class OrchestratorInvokeSuite extends FunSuite {
  private val human = AgentId("human")
  private val assistant = AgentId("assistant")
  private val input = Message(MessageData(human, None, Instant.EPOCH, Message.User("hello")))

  for filesystem <- List(false, true) do {
    val backend = if filesystem then "filesystem" else "memory"

    test(
      s"$backend: invocation saves exact input/final answer independently of sessions and private intermediate output"
    ) {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          existing = SessionId.unsafe("unrelated")
          _ <- live.createSession(existing, Chunk(human))
          previous <- live.append(existing, human, Chunk(Message.User("must not become context")))
          execution = program { context =>
            for {
              saved <- live.listMessages
              _ <- ZIO.succeed {
                assert(saved.contains(input))
                assertEquals(context.messages, Chunk[MessagePayload](input.payload))
              }
            } yield AgentTurnResult(
              AgentResult(assistant, "answer"),
              context
                .append(
                  MessagePayload.Reasoning(None, ProviderContinuation(ProviderId.unsafe("private"), None, "secret"))
                )
                .append(Message.Assistant("answer"))
            )
          }
          result <- live.invoke(input, execution)
          messages <- live.listMessages
          unchanged <- live.loadSession(existing)
          reopened <- if filesystem then open(root, true).flatMap(_.listMessages) else live.listMessages
        } yield {
          assertEquals(result.payload, Message.Assistant("answer"))
          assertEquals(result.agentId, assistant)
          assertEquals(result.parentId, Some(input.id))
          assertEquals(result.id, MessageId.from(result.data))
          assertEquals(messages.map(_.id).toSet, (previous.messages :+ input :+ result).map(_.id).toSet)
          assertEquals(reopened, messages)
          assertEquals(unchanged, previous)
          assert(!messages.exists(_.payload.isInstanceOf[MessagePayload.Reasoning]))
        })
      }
    }

    test(s"$backend: registered blob uploads can finish after input acceptance but before agent execution") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          blobId = BlobId.fresh()
          audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(blobId, AudioFormat.Wav)))
          upload <- live.beginBlobUpload(blobId, 3)
          called <- Ref.make(false)
          execution = program(context =>
            called.set(true) *> live.readBlob(blobId).map { blob =>
              assertEquals(blob.bytes, Chunk[Byte](1, 2, 3))
              assertEquals(context.messages, Chunk[MessagePayload](audio.payload))
              answered(context)
            }
          )
          fiber <- live.invoke(audio, execution).fork
          _ <- live.listMessages.repeatUntil(_.exists(_.id == audio.id))
          _ <- upload.append(0, Chunk[Byte](1))
          before <- called.get
          _ <- upload.append(1, Chunk[Byte](2, 3))
          _ <- upload.complete
          response <- fiber.join
          after <- called.get
          sessions <- live.listSessions
        } yield {
          assert(!before)
          assert(after)
          assertEquals(response.parentId, Some(audio.id))
          assertEquals(sessions, Chunk.empty)
        })
      }
    }

    test(s"$backend: unknown or aborted blob retains accepted input and never starts execution") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          called <- Ref.make(false)
          execution = program(context => called.set(true).as(answered(context)))
          missingId = BlobId.fresh()
          missing = Message(input.data.copy(payload = MessagePayload.AudioAttachment(missingId, AudioFormat.Wav)))
          unknown <- live.invoke(missing, execution).either
          id = BlobId.fresh()
          audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(id, AudioFormat.Wav)))
          upload <- live.beginBlobUpload(id, 1)
          pending <- live.invoke(audio, execution).either.fork
          _ <- live.listMessages.repeatUntil(_.exists(_.id == audio.id))
          // Observe the dependency wait after input publication.
          _ <- (ZIO.yieldNow *> pending.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
          _ <- upload.abort
          aborted <- pending.join
          count <- called.get
          stored <- live.listMessages
          sessions <- live.listSessions
        } yield {
          assertEquals(unknown, Left(YallmoError.BlobMissing(missingId)))
          // The dependency may be captured before Abort (typed failure) or afterward (missing); neither may execute.
          assert(
            aborted == Left(YallmoError.BlobUploadFailed(BlobUploadFailure.Aborted)) ||
              aborted == Left(YallmoError.BlobMissing(id))
          )
          assert(!count)
          assertEquals(stored.map(_.id).toSet, Set(missing.id, audio.id))
          assertEquals(sessions, Chunk.empty)
        })
      }
    }

    test(s"$backend: invalid input and unregistered participants cannot accept a message") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          execution = program(_ => ZIO.dieMessage("Invalid invocation must not execute"))
          invalid = Chunk(
            input.copy(id = MessageId.sha256("wrong")),
            Message(input.data.copy(parentId = Some(input.id))),
            Message(input.data.copy(agentId = AgentId("unknown")))
          )
          results <- ZIO.foreach(invalid)(live.invoke(_, execution).either)
          executor = new ScalaExecutor {
            def isAvailable = ZIO.succeed(true)
            def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
              ZIO.dieMessage("Invalid invocation must not execute Scala")
          }
          manualResults <- ZIO.foreach(invalid)(live.invoke(_, execution, Some(executor)).either)
          unknown = new AgentInvocation[Any] {
            val agentId = AgentId("unknown")
            def invoke(input: MessagePayload): IO[YallmoError, InvocationOutput] = ZIO.never
          }
          invalidAgent <- live.invoke(input, unknown).either
          invalidManualAgent <- live.invoke(input, unknown, Some(executor)).either
          stored <- live.listMessages
          sessions <- live.listSessions
        } yield {
          assert(results.forall(_.isLeft))
          assert(manualResults.forall(_.isLeft))
          assertEquals(invalidAgent, Left(YallmoError.UnknownAgent(AgentId("unknown"))))
          assertEquals(invalidManualAgent, Left(YallmoError.UnknownAgent(AgentId("unknown"))))
          assertEquals(stored, Chunk.empty)
          assertEquals(sessions, Chunk.empty)
        })
      }
    }

    test(s"$backend: payload-flexible recipients preserve input, parent and exact non-text responses") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          parent <- live.invoke(input, program(context => ZIO.succeed(answered(context))))
          payloads = Chunk[MessagePayload](
            Message.Assistant("forwarded answer"),
            Message.Assistant(""),
            Message.Instructions("submitted instructions"),
            Message.Context("context", "forwarded data"),
            Message.ToolCall(
              FunctionCall(
                FunctionCallId.unsafe("call"),
                ScalamodeToolDefinition.Execute,
                """{"code":"42"}""",
                workspace = WorkspaceContext.Here
              )
            ),
            Message.ToolOutput(
              FunctionGenericOutput(
                FunctionCallId.unsafe("previous"),
                FunctionKey.unsafe("other"),
                "previous output",
                workspace = WorkspaceContext.Here
              )
            )
          )
          results <- ZIO.foreach(payloads) { payload =>
            val request = Message(input.data.copy(parentId = Some(parent.id), payload = payload))
            val recipient = new AgentInvocation[Any] {
              val agentId = assistant
              def invoke(received: MessagePayload): IO[YallmoError, InvocationOutput] =
                ZIO.succeed {
                  assertEquals(received, payload)
                  InvocationOutput(received)
                }
            }
            live.invoke(request, recipient).map(result => (request, result))
          }
          stored <- live.listMessages
          sessions <- live.listSessions
          reopened <- if filesystem then open(root, true).flatMap(_.listMessages) else live.listMessages
        } yield {
          results.foreach { case (request, response) =>
            assertEquals(response.parentId, Some(request.id))
            assertEquals(response.agentId, assistant)
            assertEquals(response.payload, request.payload)
            assert(stored.contains(request) && stored.contains(response))
          }
          assertEquals(reopened, stored)
          assertEquals(sessions, Chunk.empty)
        })
      }
    }

    test(s"$backend: failure and interruption preserve input but do not fabricate a response") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          failed <- live.invoke(input, program(_ => ZIO.fail(YallmoError.InvalidAgentDecision("failed")))).either
          started <- Promise.make[Nothing, Unit]
          running <- live.invoke(input, program(_ => started.succeed(()) *> ZIO.never)).fork
          _ <- started.await
          _ <- running.interrupt
          stored <- live.listMessages
          sessions <- live.listSessions
        } yield {
          assert(failed.isLeft)
          assertEquals(stored, Chunk(input))
          assertEquals(sessions, Chunk.empty)
        })
      }
    }

    test(s"$backend: a single-message invocation cannot execute model-requested actions") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          calls <- Ref.make(0)
          tool = new AgentFunction[Any] {
            val definition = FunctionToolDefinition(
              FunctionKey.unsafe("probe"),
              "Must not execute"
            )
            def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
              calls.update(_ + 1).as(ExternalFunctionResult("unexpected"))
          }
          agent = new AgentInstance[Any] {
            val id = assistant
            def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
              ZIO.succeed(
                AgentTurn(
                  None,
                  AgentDecision.Actions(
                    Chunk(
                      LlmAction.CallExternalFunction(ExternalFunctionCall(tool.definition.name, "{}"))
                    )
                  )
                )
              )
          }
          invocation = new AgentRunner[Any](Map(tool.definition.name -> tool))
            .invocation(agent, StaticContext[Any]("Test", functions = Chunk(tool.definition)))
          result <- live.invoke(input, invocation).either
          executed <- calls.get
          stored <- live.listMessages
        } yield {
          assertEquals(result, Left(YallmoError.InvalidAgentDecision("Agent actions require Orchestrator.submit")))
          assertEquals(executed, 0)
          assertEquals(stored, Chunk(input))
        })
      }
    }

    test(s"$backend: single-message invocations reject a blank final answer") {
      directory { root =>
        run(for {
          live <- open(root, filesystem)
          result <- live
            .invoke(
              input,
              program(context => ZIO.succeed(answered(context).copy(result = AgentResult(assistant, " \n "))))
            )
            .either
          stored <- live.listMessages
        } yield {
          assertEquals(
            result,
            Left(YallmoError.InvalidAgentDecision("Agent invocation must return a non-blank answer"))
          )
          assertEquals(stored, Chunk(input))
        })
      }
    }

  }

  test(
    "FileEdited survives direct invocation and session replay while failed or externally submitted results stay untyped"
  ) {
    directory { root =>
      val edits = Vector(Replacement("tail", "end"), Replacement("head", "first\nsecond"))
      val positions = Vector(AppliedEdit(2, 1), AppliedEdit(1, 1))
      val directPath = "./direct.txt"
      val sessionPath = "./session.txt"
      val directWorkspace = WorkspaceContext.Local(root.toString)
      val arguments = FilesystemWriteToolDefinition.edit.encode(EditArguments(sessionPath, edits))
      val directArgs = FilesystemWriteToolDefinition.edit.encode(EditArguments(directPath, edits))
      val call = FunctionCall(FunctionCallId.unsafe("direct-edit"), Edit, directArgs, workspace = directWorkspace)
      val sessionCallId = FunctionCallId.unsafe("session-edit")
      val direct = FileEdited(call.id, directPath, positions, call.workspace)
      val managed = FileEdited(sessionCallId, sessionPath, positions, WorkspaceContext.Here)
      val request = Message(input.data.copy(payload = Message.ToolCall(call)))
      val forged = Message(input.data.copy(payload = Message.ToolOutput(direct)))
      val binding = WorkspaceFunction.localOnly(
        AgentFunction.provideEnvironment(new EditTool, ZEnvironment[WorkspaceFiles](LocalWorkspaceFiles.at(root)))
      )
      val runner = new AgentRunner[Any](Map(Edit -> binding))
      val context = StaticContext[Any]("Test", functions = Chunk(binding.definition))
      val program = new AgentInstance[Any] {
        val id = assistant
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
          if current.messages.contains(Message.ToolOutput(managed)) then
            ZIO.succeed(AgentTurn(Some(Message.Assistant("done")), AgentDecision.FinalAnswer("done")))
          else
            ZIO.succeed(
              AgentTurn(
                None,
                AgentDecision.Actions(
                  Chunk(
                    LlmAction.CallExternalFunction(ExternalFunctionCall(Edit, arguments, Some(sessionCallId)))
                  )
                )
              )
            )
      }
      val invocation = runner.invocation(program, context)
      val execution = runner.execution(program, context)
      val session = SessionId.unsafe("file-edited")
      run(for {
        _ <- ZIO.attempt {
          Files.writeString(root.resolve(directPath), "head\ntail")
          Files.writeString(root.resolve(sessionPath), "head\ntail")
        }
        live <- open(root, true)
        output <- live.invoke(request, invocation)
        failedCall = call.copy(id = FunctionCallId.unsafe("missing-match"))
        failed <- live.invoke(Message(request.data.copy(payload = Message.ToolCall(failedCall))), invocation)
        rejectedInput <- live.invoke(forged, invocation).either
        _ <- live.createSession(session, Chunk(human, assistant))
        rejectedAppend <- live.append(session, human, Chunk(forged.payload)).either
        compatibility <- (live.turn(
          assistant,
          AgentTurnRequest("model", Chunk(forged.payload))
        ): @scala.annotation.nowarn("cat=deprecation")).either
        submitted <- live.submit(session, human, AgentTask("edit session"), execution)
        reopened <- open(root, true)
        savedDirect <- reopened.getMessage(output.id)
        savedForged <- reopened.getMessage(forged.id)
        savedSession <- reopened.loadSession(session)
        resumed <- reopened.submit(session, human, AgentTask("continue"), execution)
      } yield {
        assertEquals(output.parentId, Some(request.id))
        assertEquals(output.payload, Message.ToolOutput(direct))
        assertEquals(savedDirect, Some(output))
        failed.payload match {
          case MessagePayload.ToolOutput(value: FunctionGenericOutput) =>
            assertEquals(value.callId, failedCall.id)
            assertEquals(value.name, Edit)
            assert(value.output.contains("oldText not found"))
          case other => fail(s"Expected generic edit failure, got $other")
        }
        val rejection = Left(YallmoError.InvalidMessage("FileEdited results are runner-owned"))
        assertEquals(rejectedInput, rejection)
        assertEquals(rejectedAppend, rejection)
        assertEquals(compatibility, rejection)
        assertEquals(savedForged, None)
        assertEquals(savedSession, submitted.session)
        assert(
          savedSession.messages.exists(
            _.payload == Message.ToolCall(
              FunctionCall(sessionCallId, Edit, arguments, workspace = WorkspaceContext.Here)
            )
          )
        )
        assert(savedSession.messages.exists(_.payload == Message.ToolOutput(managed)))
        assertEquals(resumed.result.text, "done")
        assertEquals(resumed.session.messages.count(_.payload == Message.ToolOutput(managed)), 1)
        assertEquals(Files.readString(root.resolve(directPath)), "first\nsecond\nend")
        assertEquals(Files.readString(root.resolve(sessionPath)), "first\nsecond\nend")
      })
    }
  }

  test("the runner rejects mismatched FileEdited and edit result types, including mismatched direct output identity") {
    directory { root =>
      val callId = FunctionCallId.unsafe("wrong-type")
      val read = FilesystemToolDefinition.ReadDefinition
      val edit = FilesystemWriteToolDefinition.EditDefinition
      val changed = ExternalFunctionResult.FileEdited("file", Vector(AppliedEdit(1, 1)))
      val args = FilesystemWriteToolDefinition.edit.encode(EditArguments("file", Vector(Replacement("old", "new"))))
      val program = new AgentInstance[Any] {
        val id = assistant
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext) = ZIO.dieMessage("Unexpected next")
      }
      run(for {
        live <- open(root, false)
        failed <- ZIO.foreach(
          List((read, """{"path":"file"}""", changed), (edit, args, ExternalFunctionResult("generic")))
        ) { (definitionValue, arguments, result) =>
          val tool = new AgentFunction[Any] {
            val definition = definitionValue
            def execute(call: ExternalFunctionCall) = ZIO.succeed(result)
          }
          val invocation = new AgentRunner[Any](Map(definitionValue.name -> tool))
            .invocation(program, StaticContext[Any]("Test", functions = Chunk(definitionValue)))
          val call = FunctionCall(callId, definitionValue.name, arguments, workspace = WorkspaceContext.Here)
          live.invoke(Message(input.data.copy(payload = Message.ToolCall(call))), invocation)
        }
        call = FunctionCall(callId, Edit, args, workspace = WorkspaceContext.Here)
        output = FileEdited(call.id, changed.path, changed.edits, call.workspace)
        mismatched <- ZIO.foreach(
          List(
            output.copy(callId = FunctionCallId.unsafe("different")),
            output.copy(workspace = WorkspaceContext.Local(root.toString))
          )
        ) { result =>
          val invocation = new AgentInvocation[Any] {
            val agentId = assistant
            def invoke(input: MessagePayload) = ZIO.succeed(InvocationOutput(Message.ToolOutput(result)))
          }
          live.invoke(Message(input.data.copy(payload = Message.ToolCall(call))), invocation).either
        }
      } yield {
        failed.foreach { message =>
          message.payload match {
            case MessagePayload.ToolOutput(value: FunctionGenericOutput) =>
              assert(value.output.contains("InvalidAgentDecision"))
            case other => fail(s"Expected a generic result-type failure, got $other")
          }
        }
        assert(mismatched.forall(_.isLeft))
      })
    }
  }

  test("a failed input persistence never starts execution") {
    directory { root =>
      run(for {
        live <- open(root, true)
        _ <- ZIO.attempt {
          Files.delete(root.resolve("objects.jsonl")); Files.createDirectory(root.resolve("objects.jsonl"))
        }
        called <- Ref.make(false)
        result <- live.invoke(input, program(context => called.set(true).as(answered(context)))).either
        count <- called.get
      } yield {
        assert(result.swap.toOption.exists(_.isInstanceOf[YallmoError.StorageFailed]))
        assert(!count)
      })
    }
  }

  test("a failed response persistence is not reported as successful execution") {
    directory { root =>
      run(for {
        live <- open(root, true)
        result <- live
          .invoke(
            input,
            program(context =>
              live.listMessages.flatMap { saved =>
                ZIO
                  .attempt {
                    assert(saved.contains(input))
                    Files.delete(root.resolve("objects.jsonl"))
                    Files.createDirectory(root.resolve("objects.jsonl"))
                  }
                  .mapError(error => YallmoError.StorageFailure("test fault", error))
                  .as(answered(context))
              }
            )
          )
          .either
      } yield assert(result.swap.toOption.exists(_.isInstanceOf[YallmoError.StorageFailed])))
    }
  }

  test("reusing an input is not an execution replay ledger or a new session") {
    directory { root =>
      run(for {
        live <- open(root, false)
        calls <- Ref.make(0)
        execution = program(context => calls.update(_ + 1).as(answered(context)))
        _ <- live.invoke(input, execution)
        _ <- live.invoke(input, execution)
        count <- calls.get
        stored <- live.listMessages
        sessions <- live.listSessions
      } yield {
        assertEquals(count, 2)
        assertEquals(stored.count(_.id == input.id), 1)
        assertEquals(sessions, Chunk.empty)
      })
    }
  }

  test("standalone message persistence is idempotent, validates parent references, and never creates a session") {
    directory { root =>
      run(for {
        live <- open(root, true)
        child = Message(
          input.data.copy(parentId = Some(input.id), agentId = assistant, payload = Message.Assistant("reply"))
        )
        orphan <- live.storage.putMessage(child).either
        _ <- live.storage.putMessage(input)
        _ <- live.storage.putMessage(child)
        _ <- live.storage.putMessage(child)
        badHash <- live.storage.putMessage(child.copy(id = input.id)).either
        reopened <- open(root, true)
        messages <- reopened.listMessages
        sessions <- reopened.listSessions
      } yield {
        assert(orphan.isLeft)
        assert(badHash.isLeft)
        assertEquals(messages.map(_.id).toSet, Set(input.id, child.id))
        assertEquals(messages.size, 2)
        assertEquals(sessions, Chunk.empty)
      })
    }
  }

  private def program(runContext: RunContext => IO[YallmoError, AgentTurnResult]): AgentInvocation[Any] =
    new AgentRunner[Any](Map.empty).invocation(
      new AgentInstance[Any] {
        val id = assistant
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] = {
          assertEquals(task.prompt, current.messages.head.contentStr)
          runContext(current).map(turn =>
            AgentTurn(
              None,
              AgentDecision.FinalAnswer(turn.result.text),
              turn.runContext.messages.drop(current.messages.size)
            )
          )
        }
      },
      StaticContext[Any]("Test")
    )

  private def answered(context: RunContext): AgentTurnResult =
    AgentTurnResult(AgentResult(assistant, "answer"), context.append(Message.Assistant("answer")))

  private def open(root: Path, filesystem: Boolean): IO[YallmoError, OrchestratorLive[Any]] =
    for {
      registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
        val id = assistant
        def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
          ZIO.dieMessage("Use supplied execution")
      }))
      _ <- registry.registerUser(human)
      live <- if filesystem then OrchestratorLive.filesystem(root, registry) else OrchestratorLive.inMemory(registry)
    } yield live

  private def run[A](effect: ZIO[Any, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe
      .run(effect.timeoutFail(new AssertionError("Invocation test timed out"))(10.seconds))
      .getOrThrowFiberFailure()
  }

  private def directory(test: Path => Unit): Unit = {
    val root = Files.createTempDirectory("yallmo-invoke-")
    try test(root)
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }
}
