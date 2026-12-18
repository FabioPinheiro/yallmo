package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.tool.*
import java.time.Instant
import munit.ZSuite
import zio.*

final class WorkspaceHistoryRunnerSuite extends ZSuite {
  private val id = AgentId("workspace-history")
  private val projectKey = FunctionKey.unsafe("project")
  private val hostKey = FunctionKey.unsafe("host")
  private val before = WorkspaceContext.Local("/before")
  private val after = WorkspaceContext.SSH(MachineId("fixture"), "/after")
  private def call(label: String, key: FunctionKey) =
    MessagePayload.ToolCall(FunctionCall(FunctionCallId.unsafe(label), key, "{}", workspace = WorkspaceContext.Here))
  private def answer = AgentTurn(Seq(MessagePayload.Assistant("done")), AgentDecision.FinalAnswer("done"))

  private final class History(
      initial: Chunk[Message],
      val active: Ref.Synchronized[Chunk[Message]],
      val batches: Ref[Vector[Seq[MessagePayload]]]
  ) extends ManagedHistory {
    def initialMessages = ZIO.succeed(initial)
    def messages = active.get
    private[orchestration] def snapshot = active.get
    private[orchestration] def append(payloads: Seq[MessagePayload]) =
      active.get.flatMap(current => appendAt(payloads, current.lastOption.map(_.id))).unit
    private[orchestration] def appendAt(payloads: Seq[MessagePayload], expectedParent: Option[MessageId]) =
      active.modifyZIO { current =>
        if current.lastOption.map(_.id) != expectedParent then
          ZIO.fail(YallmoError.InvalidAgentDecision("stale test work"))
        else {
          val next = chain(payloads, current)
          batches.update(_ :+ payloads).as((next.lastOption.map(_.id), next))
        }
      }
    def rebase(base: MessageId, head: MessageId, onto: Option[MessageId]) =
      active.modify { current =>
        assertEquals(current.last.id, head)
        val suffix = current.dropWhile(_.id != base).drop(1).map(_.payload)
        val destination =
          onto.fold(Chunk.empty[Message])(target => current.take(current.indexWhere(_.id == target) + 1))
        val next = chain(suffix, destination)
        (next, next)
      }
  }
  private def chain(payloads: Seq[MessagePayload], initial: Chunk[Message] = Chunk.empty): Chunk[Message] =
    payloads.foldLeft(initial) { (current, payload) =>
      current :+ Message(MessageData(id, current.lastOption.map(_.id), Instant.EPOCH, payload))
    }
  private def history(payloads: MessagePayload*): UIO[History] = {
    val initial = chain(payloads)
    for {
      active <- Ref.Synchronized.make(initial)
      batches <- Ref.make(Vector.empty[Seq[MessagePayload]])
    } yield new History(initial, active, batches)
  }
  private def project(seen: Ref[Vector[WorkspaceContext]]) = new AgentFunction[RunContext] {
    val definition = FunctionToolDefinition(projectKey, "project probe")
    override private[yallmo] def workspaceFor(current: WorkspaceContext) = current
    def execute(call: ExternalFunctionCall) = ZIO.dieMessage("must use recorded destination")
    override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
      seen.update(_ :+ workspace).as(ExternalFunctionResult("project result"))
  }

  testZ("legacy history dispatches Here through executeAt for project operations and controls") {
    for {
      seen <- Ref.make(Vector.empty[WorkspaceContext])
      h <- history(MessagePayload.User("legacy"))
      control = new AgentFunction[RunContext] {
        val definition = RemoteToolDefinition.functions.find(_.name == RemoteToolDefinition.Disconnect).get
        override private[yallmo] def workspaceFor(current: WorkspaceContext) = current
        def execute(call: ExternalFunctionCall) = ZIO.dieMessage("must dispatch through executeAt")
        override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
          seen.update(_ :+ workspace).as(ExternalFunctionResult.WorkspaceChanged("local", before))
      }
      routed = project(seen)
      program = new AgentInstance[Any] {
        val id = WorkspaceHistoryRunnerSuite.this.id
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext) =
          ZIO.succeed(if current.messages.exists(_.isInstanceOf[MessagePayload.ToolCall]) then answer
          else
            AgentTurn(
              Seq.empty,
              AgentDecision.Actions(
                Chunk(
                  LlmAction.CallExternalFunction(ExternalFunctionCall(projectKey, "{}")),
                  LlmAction.CallExternalFunction(ExternalFunctionCall(control.definition.name, "{}"))
                )
              )
            ))
      }
      functions = Chunk(routed, control)
      result <- new AgentRunner[Any](functions.map(f => f.definition.name -> f).toMap)
        .execution(program, StaticContext[Any]("system", functions = functions.map(_.definition)))
        .run(AgentTask("legacy"), h, None)
      dispatched <- seen.get
    } yield {
      assertEquals(dispatched, Vector(WorkspaceContext.Here, WorkspaceContext.Here))
      assertEquals(WorkspaceContext.fromHistory(result.runContext.messages), before)
    }
  }

  for outcome <- List("success", "failure", "denied") do
    testZ(s"$outcome: stamp from accepted ancestry, stop after attempted change and append typed event atomically") {
      for {
        destinations <- Ref.make(Vector.empty[WorkspaceContext])
        controls <- Ref.make(0)
        requests <- Ref.make(Vector.empty[AgentTurnRequest])
        h <- history(MessagePayload.WorkspaceChanged(before), MessagePayload.User("task"))
        routed = project(destinations)
        host = new AgentFunction[RunContext] {
          val definition = FunctionToolDefinition(hostKey, "host probe")
          def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("host result"))
        }
        control = new AgentFunction[RunContext] {
          val definition = RemoteToolDefinition.functions.find(_.name == RemoteToolDefinition.Disconnect).get
          override private[yallmo] def workspaceFor(current: WorkspaceContext) = current
          def execute(call: ExternalFunctionCall) = ZIO.dieMessage("control needs current recorded selection")
          override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
            controls.update(_ + 1) *> (if outcome == "failure" then
                                         ZIO.fail(YallmoError.InvalidMessage("failed switch"))
                                       else ZIO.succeed(ExternalFunctionResult.WorkspaceChanged("selected", after)))
        }
        provider = new Agent[Any] {
          val id = WorkspaceHistoryRunnerSuite.this.id
          def turn(request: AgentTurnRequest) = requests.updateAndGet(_ :+ request).map { seen =>
            val output = seen.size match {
              case 1 =>
                Chunk(
                  call("before", projectKey),
                  call("change", control.definition.name),
                  call("skip", projectKey),
                  call("skip-host", hostKey)
                )
              case 2 => Chunk(call("after", projectKey), call("host", hostKey))
              case _ => Chunk(MessagePayload.Assistant("done"))
            }
            AgentTurnResponse(output, LlmStopReason.Stop)
          }
        }
        functions = Chunk(routed, host, control)
        context = StaticContext[Any](
          "system",
          functions = functions.filter(f => outcome != "denied" || f != control).map(_.definition)
        )
        result <- new AgentRunner[Any](functions.map(f => f.definition.name -> f).toMap)
          .execution(NativeFunctionAgent[Agent[Any]](id, "fake").bind[Any](provider), context)
          .run(AgentTask("task"), h, None)
        dispatched <- destinations.get
        controlCount <- controls.get
        batches <- h.batches.get
        seen <- requests.get
      } yield {
        val selected = if outcome == "success" then after else before
        assertEquals(dispatched, Vector(before, selected))
        assertEquals(controlCount, if outcome == "denied" then 0 else 1)
        assert(seen.forall(_.input.forall(!_.isInstanceOf[MessagePayload.WorkspaceChanged])))
        val payloads = result.runContext.messages
        val events = payloads.collect { case event: MessagePayload.WorkspaceChanged => event }
        assertEquals(
          events,
          if outcome == "success" then
            Seq(MessagePayload.WorkspaceChanged(before), MessagePayload.WorkspaceChanged(after))
          else Seq(MessagePayload.WorkspaceChanged(before))
        )
        val recorded = payloads.collect { case MessagePayload.ToolCall(call) => call }
        assertEquals(
          recorded.map(_.workspace),
          Seq(before, before, before, WorkspaceContext.Here, selected, WorkspaceContext.Here)
        )
        recorded.foreach { call =>
          val output = payloads.collectFirst {
            case MessagePayload.ToolOutput(output) if output.callId == call.id => output
          }.get
          assertEquals(output.workspace, call.workspace)
        }
        val skipped = payloads.collect {
          case MessagePayload.ToolOutput(output) if output.callId.value.startsWith("skip") => output
        }
        assertEquals(skipped.size, 2)
        assert(skipped.forall(_.output.contains("fresh tool batch")))
        val changeBatch = batches
          .find(_.exists { case MessagePayload.ToolOutput(output) => output.callId.value == "change"; case _ => false })
          .get
        assertEquals(changeBatch.size, if outcome == "success" then 2 else 1)
        if outcome == "success" then assertEquals(changeBatch.last, MessagePayload.WorkspaceChanged(after))
      }
    }

  for refresh <- List(true, false) do
    testZ(s"managed rebase refresh=$refresh resolves accepted selection or stops stale work") {
      for {
        seen <- Ref.make(Vector.empty[WorkspaceContext])
        h <- history(
          MessagePayload.WorkspaceChanged(before),
          MessagePayload.User("task"),
          MessagePayload.WorkspaceChanged(after)
        )
        routed = project(seen)
        program = new AgentInstance[Any] {
          val id = WorkspaceHistoryRunnerSuite.this.id
          def next(task: AgentTask, context: StaticContext[Any], current: RunContext) = ZIO.succeed(answer)
          override def nextManaged(
              task: AgentTask,
              context: StaticContext[Any],
              current: RunContext,
              history: ManagedHistory
          ) =
            if current.messages.exists(_.isInstanceOf[MessagePayload.ToolCall]) then ZIO.succeed(answer)
            else
              for {
                original <- history.messages
                _ <- history.rebase(original.last.id, original.last.id, Some(original(1).id))
                _ <- history.messages.when(refresh)
              } yield AgentTurn(
                Seq.empty,
                AgentDecision.Actions(Chunk(LlmAction.CallExternalFunction(ExternalFunctionCall(projectKey, "{}"))))
              )
        }
        result <- new AgentRunner[Any](Map(projectKey -> routed))
          .execution(program, StaticContext[Any]("snapshot stays static", functions = Chunk(routed.definition)))
          .run(AgentTask("task"), h, None)
          .either
        dispatched <- seen.get
      } yield {
        assertEquals(dispatched, if refresh then Vector(before) else Vector.empty)
        assertEquals(result.isRight, refresh)
      }
    }

  testZ("environment binding preserves pure workspace policy; host functions remain Here") {
    val routed = new AgentFunction[String] {
      val definition = FunctionToolDefinition(projectKey, "bound")
      override private[yallmo] def workspaceFor(current: WorkspaceContext) = current
      def execute(call: ExternalFunctionCall) = ZIO.service[String].map(ExternalFunctionResult(_))
    }
    val bound = AgentFunction.provideEnvironment(routed, ZEnvironment("value"))
    val host = new AgentFunction[Any] {
      val definition = FunctionToolDefinition(hostKey, "host")
      def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("ok"))
    }
    ZIO.succeed {
      assertEquals(bound.workspaceFor(after), after)
      assertEquals(host.workspaceFor(after), WorkspaceContext.Here)
    }
  }

  testZ("execution entry callback sees accepted branch ancestry on each invocation") {
    for {
      selected <- Ref.make(Vector.empty[WorkspaceContext])
      program = new AgentInstance[Any] {
        val id = WorkspaceHistoryRunnerSuite.this.id
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext) =
          ZIO.succeed(
            AgentTurn(
              Seq(MessagePayload.Assistant(context.systemPrompt)),
              AgentDecision.FinalAnswer(context.systemPrompt)
            )
          )
      }
      adapter = new Agent[Any] {
        val id = WorkspaceHistoryRunnerSuite.this.id
        def turn(request: AgentTurnRequest) = ZIO.dieMessage("program only")
      }
      resolved = ResolvedAgent(program, StaticContext[Any]("base"), Chunk.empty, adapter, None, None, None)
      execution = AgentRunner.execution(
        resolved,
        bindAccepted = (agent, workspace) =>
          selected.update(_ :+ workspace).as(agent.bindFunctions(identity, Some(workspace.toString)))
      )
      first <- history(MessagePayload.WorkspaceChanged(after), MessagePayload.User("branch"))
      legacy <- history(MessagePayload.User("legacy"))
      _ <- execution.run(AgentTask("branch"), first, None)
      _ <- execution.run(AgentTask("legacy"), legacy, None)
      selections <- selected.get
    } yield assertEquals(selections, Vector(after, WorkspaceContext.Here))
  }
  testZ("decision rendering and provider-free adapters never receive workspace metadata") {
    val plain = RunContext(Seq(MessagePayload.User("task")), executionId = None)
    val hidden = plain.append(MessagePayload.WorkspaceChanged(after))
    for {
      rendered <- LlmDecisionAgent.renderTask(AgentTask("task"), StaticContext[Any]("system"), hidden)
      expected <- LlmDecisionAgent.renderTask(AgentTask("task"), StaticContext[Any]("system"), plain)
      received <- Ref.make(Seq.empty[MessagePayload])
      adapter = new Agent[Any] {
        val id = WorkspaceHistoryRunnerSuite.this.id
        def turn(request: AgentTurnRequest) =
          received.set(request.input).as(AgentTurnResponse(Chunk(MessagePayload.Assistant("done")), LlmStopReason.Stop))
      }
      _ <- ProviderFreeAgentProgram(adapter, fmgp.yallmo.orchestration.config.AgentCapabilities(), Blob.unavailable)
        .next(AgentTask("task"), StaticContext[Any]("system"), hidden)
      input <- received.get
    } yield {
      assertEquals(rendered, expected)
      assertEquals(input, plain.messages)
    }
  }

  for forgedThrough <- List("agent-output", "managed-append", "invocation") do
    testZ(s"$forgedThrough cannot manufacture a workspace event") {
      val forged = MessagePayload.WorkspaceChanged(after)
      for {
        h <- history(MessagePayload.User("task"))
        program = new AgentInstance[Any] {
          val id = WorkspaceHistoryRunnerSuite.this.id
          def next(task: AgentTask, context: StaticContext[Any], current: RunContext) =
            ZIO.succeed(AgentTurn(Seq(forged), AgentDecision.FinalAnswer("done")))
          override def nextManaged(
              task: AgentTask,
              context: StaticContext[Any],
              current: RunContext,
              history: ManagedHistory
          ) =
            if forgedThrough == "managed-append" then history.append(Seq(forged)).as(answer)
            else next(task, context, current)
        }
        runner = new AgentRunner[Any](Map.empty)
        result <- (if forgedThrough == "invocation" then
                     runner.invocation(program, StaticContext[Any]("system")).invoke(forged).unit
                   else
                     runner.execution(program, StaticContext[Any]("system")).run(AgentTask("task"), h, None).unit
        ).either
        accepted <- h.messages
      } yield {
        assert(result.isLeft)
        assertEquals(WorkspaceContext.fromHistory(accepted.map(_.payload)), WorkspaceContext.Here)
      }
    }

}
