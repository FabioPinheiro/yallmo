package fmgp.yallmo.orchestration

import fmgp.yallmo.skill.SkillContent

import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionKey, FunctionToolDefinition}
import fmgp.yallmo.skill.{Skill, ReadSkillTool}
import fmgp.yallmo.tool.SkillsToolDefinition
import fmgp.yallmo.orchestration.config.AgentCapabilities

import RunnerTestSupport.*

import fmgp.yallmo.model.YallmoError
import zio.*
import munit.FunSuite
import scala.concurrent.Future
import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
final class NativeFunctionAgentSuite extends FunSuite:
  private val NativeId = AgentId("native")

  private val visible = Skill(
    "grill&<>\"'",
    "Use <heat> & \"care\"; it's safe",
    SkillContent("PRIVATE BODY"),
    sections = Map("private/path.md" -> SkillContent("PRIVATE SECTION"))
  )
  private val hidden = Skill("hidden", "PRIVATE HIDDEN", SkillContent("PRIVATE BODY"), disableModelInvocation = true)
  private val denied = Skill("denied", "PRIVATE DENIED", SkillContent("PRIVATE BODY"))

  for (label, skills, policy, expected) <- List(
      (
        "visible",
        Chunk(visible, hidden, denied),
        AgentCapabilities(skills = Some(Set(visible.name, hidden.name))),
        s"System\n\n${Skill.renderCatalog(Seq(visible))}\n\n${SkillsToolDefinition.ActivationGuidance}"
      ),
      ("empty", Chunk.empty[Skill], AgentCapabilities(), "System"),
      ("disabled", Chunk(hidden), AgentCapabilities(), "System"),
      ("denied", Chunk(denied), AgentCapabilities(skills = Some(Set.empty)), "System")
    )
  do
    test(s"$label native catalog sends only permitted metadata in the provider request") {
      runZIO {
        for {
          requests <- Ref.make(Chunk.empty[AgentTurnRequest])
          client = new Agent[Any] {
            val id: AgentId = NativeId
            def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
              requests
                .update(_ :+ request)
                .as(AgentTurnResponse(Chunk(MessagePayload.Assistant("done")), LlmStopReason.Stop))
          }
          program = NativeFunctionAgent[Agent[Any]](NativeId, "test-model", capabilities = policy).bind[Any](client)
          reader = ReadSkillTool(skills)
          _ <- new AgentRunner[Any](Map(reader.definition.name -> reader))
            .run(
              program,
              AgentTask("Hello"),
              StaticContext[Any](
                "System",
                functions = Chunk(reader.definition),
                skills = skills,
                tools = Chunk(SkillsToolDefinition)
              )
            )
          seen <- requests.get
        } yield seen
      } { requests =>
        assertEquals(requests.size, 1)
        assertEquals(
          requests.head.modelInput,
          Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions(expected))
        )
        assert(!requests.head.modelInput.toString.contains("PRIVATE"))
        assert(!requests.head.modelInput.toString.contains("private/path.md"))
        assertEquals(requests.head.tools, Chunk(SkillsToolDefinition.ReadSkillDefinition))
        if label == "visible" then {
          assert(expected.contains("<name>grill&amp;&lt;&gt;&quot;&apos;</name>"))
          assert(
            expected.contains("<description>Use &lt;heat&gt; &amp; &quot;care&quot;; it&apos;s safe</description>")
          )
          assertEquals(expected.sliding("<skill>".length).count(_ == "<skill>"), 1)
        }
      }
    }

  for (reason, withCall) <- List(
      LlmStopReason.Stop -> false,
      LlmStopReason.Length -> false,
      LlmStopReason.Length -> true,
      LlmStopReason.ContentFilter -> false,
      LlmStopReason.ContentFilter -> true
    )
  do
    test(
      s"native $reason rejects commentary-only or truncated output without retry or tool execution (call=$withCall)"
    ) {
      runZIO {
        for {
          turns <- Ref.make(0)
          executions <- Ref.make(0)
          call = FunctionCall(
            FunctionCallId.unsafe("once"),
            FunctionKey.unsafe("probe"),
            "{}",
            workspace = WorkspaceContext.Here
          )
          phase = if reason == LlmStopReason.Stop then AssistantPhase.Commentary else AssistantPhase.FinalAnswer
          output = Chunk[MessagePayload](Message.Assistant("partial", Some(phase))) ++ Option.when(withCall)(
            Message.ToolCall(call)
          )
          client = new Agent[Any] {
            val id = NativeId
            def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
              turns.update(_ + 1).as(AgentTurnResponse(output, reason))
          }
          probe = new AgentFunction[Any] {
            val definition = FunctionToolDefinition(call.name, "Probe")
            def execute(call: ExternalFunctionCall) = executions.update(_ + 1).as(ExternalFunctionResult("unexpected"))
          }
          result <- new AgentRunner[Any](Map(call.name -> probe))
            .run(
              NativeFunctionAgent[Agent[Any]](NativeId, "test-model").bind[Any](client),
              AgentTask("test"),
              StaticContext[Any]("System", functions = Chunk(probe.definition))
            )
            .either
          count <- executions.get
          requests <- turns.get
        } yield (result, count, requests)
      } { case (result, count, requests) =>
        assert(result.left.exists(_.isInstanceOf[YallmoError.InvalidAgentDecision]))
        assertEquals(count, 0)
        assertEquals(requests, 1)
      }
    }

  test("runner records provider calls and links the trusted output before the next native turn") {
    runZIO {
      for {
        requests <- Ref.make(Chunk.empty[AgentTurnRequest])
        call = FunctionCall(
          FunctionCallId.unsafe("call-clock"),
          FunctionKey.unsafe("clock"),
          "{}",
          workspace = WorkspaceContext.Here
        )
        continuation = ProviderContinuation(ProviderId.unsafe("openai-codex-responses"), Some("rs-1"), "encrypted")
        client = new Agent[Any] {
          override val id: AgentId = AgentId("test-client")

          override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
            requests.updateAndGet(_ :+ request).map {
              case history if history.size == 1 =>
                AgentTurnResponse(
                  Chunk(
                    Message.Assistant("Checking", Some(AssistantPhase.Commentary)),
                    Message.Reasoning(Some("Checking the time"), continuation),
                    Message.ToolCall(call)
                  ),
                  LlmStopReason.ToolUse
                )
              case _ =>
                AgentTurnResponse(
                  Chunk(
                    Message.Assistant("Checked", Some(AssistantPhase.Commentary)),
                    Message.Assistant("It is noon.", Some(AssistantPhase.FinalAnswer))
                  ),
                  LlmStopReason.Stop
                )
            }
        }
        tool = new AgentFunction[Agent[Any]] {
          override val definition: FunctionToolDefinition =
            FunctionToolDefinition(
              FunctionKey.unsafe("clock"),
              "Returns a fixed time"
            )
          override def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
            ZIO.succeed(ExternalFunctionResult("12:00"))
        }
        runner = new AgentRunner[Agent[Any]](Map(FunctionKey.unsafe("clock") -> tool))
        run <- runner
          .runWithContext(
            NativeFunctionAgent(NativeId, "test-model"),
            AgentTask("What time is it?"),
            StaticContext[Agent[Any]]("System", functions = Chunk(tool.definition)),
            RunContext(executionId = None)
          )
          .provide(ZLayer.succeed[Agent[Any]](client))
        seenRequests <- requests.get
      } yield run -> seenRequests
    } { result =>
      assertEquals(result._1.result, AgentResult(NativeId, "It is noon."))
      assert(result._2(1).input.contains(Message.Assistant("Checking", Some(AssistantPhase.Commentary))))
      assertEquals(
        result._1.runContext.messages.last,
        Message.Assistant("It is noon.", Some(AssistantPhase.FinalAnswer))
      )
      assert(!result._1.runContext.messages.exists {
        case Message.Assistant(text, _) => text.isEmpty; case _ => false
      })
      assert(result._1.runContext.messages.exists {
        case Message.ToolCall(call) => call.id.value == "call-clock"; case _ => false
      })
      assert(result._1.runContext.messages.exists {
        case Message.ToolOutput(output) => output.output == "12:00"; case _ => false
      })
      assert(!result._2(1).input.exists {
        case Message.Assistant(text, _) => text.isEmpty; case _ => false
      })
      assert(result._2(1).input.exists {
        case Message.ToolOutput(output) => output.callId.value == "call-clock"; case _ => false
      })
      assert(result._2(1).input.exists {
        case Message.Reasoning(_, value) => value.encryptedContent == "encrypted"
        case _                           => false
      })
    }
  }

  test("native rejected and failed calls become linked outputs and rejected tools never execute") {
    runZIO {
      for {
        requests <- Ref.make(Chunk.empty[AgentTurnRequest])
        hiddenExecutions <- Ref.make(0)
        deniedExecutions <- Ref.make(0)
        invalidExecutions <- Ref.make(0)
        failingExecutions <- Ref.make(0)
        calls = Chunk(
          FunctionCall(
            FunctionCallId.unsafe("unknown"),
            FunctionKey.unsafe("missing"),
            "{}",
            workspace = WorkspaceContext.Here
          ),
          FunctionCall(
            FunctionCallId.unsafe("unadvertised"),
            FunctionKey.unsafe("hidden"),
            "{}",
            workspace = WorkspaceContext.Here
          ),
          FunctionCall(
            FunctionCallId.unsafe("denied"),
            FunctionKey.unsafe("guarded"),
            "{}",
            workspace = WorkspaceContext.Here
          ),
          FunctionCall(
            FunctionCallId.unsafe("invalid"),
            FunctionKey.unsafe("validated"),
            "{}",
            workspace = WorkspaceContext.Here
          ),
          FunctionCall(
            FunctionCallId.unsafe("failing"),
            FunctionKey.unsafe("broken"),
            "{}",
            workspace = WorkspaceContext.Here
          )
        )
        client = new Agent[Any] {
          override val id: AgentId = AgentId("test-client")

          override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
            requests.updateAndGet(_ :+ request).map {
              case history if history.size == 1 =>
                AgentTurnResponse(calls.map(Message.ToolCall.apply), LlmStopReason.ToolUse)
              case _ =>
                AgentTurnResponse(Chunk(Message.Assistant("Recovered.")), LlmStopReason.Stop)
            }
        }
        hidden = countingTool(
          FunctionKey.unsafe("hidden"),
          hiddenExecutions,
          ZIO.succeed(ExternalFunctionResult("unexpected"))
        )
        guardedBase = countingTool(
          FunctionKey.unsafe("guarded"),
          deniedExecutions,
          ZIO.succeed(ExternalFunctionResult("unexpected"))
        )
        approval = new FunctionApproval[Agent[Any]] {
          override def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall): IO[YallmoError, Unit] =
            ZIO.fail(YallmoError.FunctionApprovalDenied(definition.name, "not approved"))
        }
        guarded = FunctionApproval.guard(guardedBase, approval)
        validatedDefinition = FunctionToolDefinition(
          FunctionKey.unsafe("validated"),
          "Requires a value",
          JsonSchema.ObjectSchema(
            Map("value" -> JsonSchema.StringSchema()),
            required = Set("value"),
            additionalProperties = false
          )
        )
        validated = new AgentFunction[Agent[Any]] {
          override val definition: FunctionToolDefinition = validatedDefinition
          override def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
            invalidExecutions.update(_ + 1).as(ExternalFunctionResult("unexpected"))
        }
        broken = countingTool(
          FunctionKey.unsafe("broken"),
          failingExecutions,
          ZIO.fail(
            YallmoError.ToolExecutionFailed(
              FunctionKey.unsafe("broken"),
              "service unavailable",
              new RuntimeException("down")
            )
          )
        )
        runner = new AgentRunner[Agent[Any]](
          Map(
            FunctionKey.unsafe("hidden") -> hidden,
            FunctionKey.unsafe("guarded") -> guarded,
            FunctionKey.unsafe("validated") -> validated,
            FunctionKey.unsafe("broken") -> broken
          )
        )
        run <- runner
          .run(
            NativeFunctionAgent(NativeId, "test-model"),
            AgentTask("Run checks"),
            StaticContext[Agent[Any]](
              "System",
              functions = Chunk(
                FunctionToolDefinition(
                  FunctionKey.unsafe("missing"),
                  "Advertised but unregistered"
                ),
                guarded.definition,
                validated.definition,
                broken.definition
              )
            )
          )
          .provide(ZLayer.succeed[Agent[Any]](client))
        seenRequests <- requests.get
        hiddenCount <- hiddenExecutions.get
        deniedCount <- deniedExecutions.get
        invalidCount <- invalidExecutions.get
        failingCount <- failingExecutions.get
      } yield (run, seenRequests, hiddenCount, deniedCount, invalidCount, failingCount)
    } { result =>
      assertEquals(result._1, AgentResult(NativeId, "Recovered."))
      assertEquals((result._3, result._4, result._5, result._6), (0, 0, 0, 1))
      val outputs = result
        ._2(1)
        .input
        .collect { case Message.ToolOutput(output) => output.callId.value -> output.output }
        .toMap
      assert(outputs("unknown").contains("UnknownTool"))
      assert(outputs("unadvertised").contains("ToolUnavailableToAgent"))
      assert(outputs("denied").contains("FunctionApprovalDenied"))
      assert(outputs("invalid").contains("InvalidToolArguments"))
      assert(outputs("failing").contains("ToolExecutionFailed"))
    }
  }

  for invalid <- List("missing action", "reordered actions", "changed arguments", "duplicate ID", "final with call") do
    test(s"runner rejects $invalid before executing any output call") {
      runZIO {
        for {
          executions <- Ref.make(0)
          first = FunctionCall(
            FunctionCallId.unsafe("first"),
            FunctionKey.unsafe("probe"),
            "{}",
            workspace = WorkspaceContext.Here
          )
          second = first.copy(id = FunctionCallId.unsafe("second"))
          proposed = invalid match {
            case "missing action"    => Chunk(first)
            case "reordered actions" => Chunk(second, first)
            case "changed arguments" => Chunk(first.copy(argumentsJson = "{ }"), second)
            case "duplicate ID"      => Chunk(first, first)
            case _                   => Chunk.empty[FunctionCall]
          }
          program = new AgentInstance[Any] {
            val id = NativeId
            def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
              ZIO.succeed(
                AgentTurn(
                  Seq(MessagePayload.ToolCall(first), MessagePayload.ToolCall(second)),
                  if invalid == "final with call" then AgentDecision.FinalAnswer("invalid")
                  else
                    AgentDecision.Actions(
                      proposed.map(call =>
                        LlmAction.CallExternalFunction(
                          ExternalFunctionCall(call.name, call.argumentsJson, Some(call.id))
                        )
                      )
                    )
                )
              )
          }
          probe = new AgentFunction[Any] {
            val definition = FunctionToolDefinition(first.name, "Probe")
            def execute(call: ExternalFunctionCall) = executions.update(_ + 1).as(ExternalFunctionResult("unexpected"))
          }
          result <- new AgentRunner[Any](Map(first.name -> probe))
            .run(program, AgentTask("test"), StaticContext[Any]("System", functions = Chunk(probe.definition)))
            .either
          count <- executions.get
        } yield (result, count)
      } { case (result, count) =>
        assert(result.left.exists(_.isInstanceOf[YallmoError.InvalidAgentDecision]))
        assertEquals(count, 0)
      }
    }

  test("a reused native call ID on a later model turn is rejected before a second execution") {
    runZIO {
      for {
        turns <- Ref.make(0)
        executions <- Ref.make(0)
        call = FunctionCall(
          FunctionCallId.unsafe("once"),
          FunctionKey.unsafe("probe"),
          "{}",
          workspace = WorkspaceContext.Here
        )
        client = new Agent[Any] {
          val id = NativeId
          def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
            turns.update(_ + 1).as(AgentTurnResponse(Chunk(MessagePayload.ToolCall(call)), LlmStopReason.ToolUse))
        }
        probe = new AgentFunction[Any] {
          val definition = FunctionToolDefinition(call.name, "Probe")
          def execute(call: ExternalFunctionCall) = executions.update(_ + 1).as(ExternalFunctionResult("result"))
        }
        result <- new AgentRunner[Any](Map(call.name -> probe))
          .run(
            NativeFunctionAgent[Agent[Any]](NativeId, "test-model").bind[Any](client),
            AgentTask("test"),
            StaticContext[Any]("System", functions = Chunk(probe.definition))
          )
          .either
        count <- executions.get
        requests <- turns.get
      } yield (result, count, requests)
    } { case (result, count, requests) =>
      assert(result.left.exists(_.isInstanceOf[YallmoError.InvalidAgentDecision]))
      assertEquals(count, 1)
      assertEquals(requests, 2)
    }
  }

  private def countingTool(
      key: FunctionKey,
      executions: Ref[Int],
      result: IO[YallmoError, ExternalFunctionResult]
  ): AgentFunction[Agent[Any]] =
    new AgentFunction[Agent[Any]] {
      override val definition: FunctionToolDefinition =
        FunctionToolDefinition(key, s"$key test tool")
      override def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
        executions.update(_ + 1) *> result
    }

  private def runZIO[E, A](effect: ZIO[Any, E, A])(check: A => Unit): Future[Unit] =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.runToFuture(effect.map(check).mapError(error => FiberFailure(Cause.fail(error))))
    }
