package fmgp.yallmo.orchestration

import fmgp.yallmo.skill.{ReadSkillTool, SkillSearchTool}
import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.tool.scalamode.{ScalamodeFunction, ScalaExecutionEnvironment}
import fmgp.yallmo.tool.{
  BloodCodeOutput,
  FileEdited,
  FilesystemWriteToolDefinition,
  FunctionCall,
  FunctionCallId,
  FunctionGenericOutput,
  FunctionKey,
  FunctionToolDefinition,
  RemoteToolDefinition,
  ScalaModeOutput,
  ScalaModeResult,
  SkillLoaded,
  SkillsToolDefinition,
  WorkspaceToolDefinition,
}

import fmgp.yallmo.model.YallmoError
import java.util.UUID
import zio.*
import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.{
  AgentBudget,
  AgentResult,
  AgentTask,
  AgentTurnResult,
  ExternalFunctionCall,
  LlmAction,
  RunContext,
  StaticContext
}

/** AgentRunner is the trusted executor around an agent
  *
  *   - The agent decides: answer or call tools.
  *   - The runner executes those requests, checks permissions, and enforces limits.
  *   - The orchestrator persists messages and session (pointer to messages); the runner itself does not.
  */
final class AgentRunner[R](
    functions: Map[FunctionKey, AgentFunction[R & RunContext]],
    val runnerId: UUID = UUID.randomUUID() //  Identifier added to logs
) {

  /** Builds an opaque loop handle. Only orchestration can execute it and supply transcript persistence. */
  def execution(
      agent: AgentInstance[R],
      staticContext: StaticContext[R],
      budget: AgentBudget = AgentBudget.default
  ): AgentExecution[R] = executionWithContext(agent, staticContext, budget, resolved = false)

  private def executionWithContext(
      agent: AgentInstance[R],
      staticContext: StaticContext[R],
      budget: AgentBudget,
      resolved: Boolean
  ): AgentExecution[R] =
    new AgentExecution[R] {
      override val agentId: AgentId = agent.id
      override private[orchestration] def run(
          task: AgentTask,
          history: ManagedHistory,
          cacheKey: Option[CacheKey]
      ): ZIO[R, YallmoError, AgentTurnResult] =
        runAccepted(agent, task, staticContext, budget, history, resolved, cacheKey)
    }

  /** Builds a single-message recipient for Orchestrator.invoke, never a model/tool loop.
    *
    * Explicit tool-call inputs execute just that tool. Other inputs produce at most one agent turn; a decision to
    * execute actions is rejected and must instead be submitted through the session execution boundary.
    */
  def invocation(
      agent: AgentInstance[R],
      staticContext: StaticContext[R],
      budget: AgentBudget = AgentBudget.default
  ): AgentInvocation[R] = invocationWithContext(agent, staticContext, budget, resolved = false)

  private def invocationWithContext(
      agent: AgentInstance[R],
      staticContext: StaticContext[R],
      budget: AgentBudget,
      resolved: Boolean,
      scalamodeExecutor: Option[ScalaExecutor] = None
  ): AgentInvocation[R] =
    new AgentInvocation[R] {
      override val agentId: AgentId = agent.id
      override private[orchestration] def invoke(input: MessagePayload): ZIO[R, YallmoError, InvocationOutput] =
        (for {
          executionId <- ZIO.succeed(ExecutionId.fresh)
          _ <- AgentRunner.validateExternalPayload(input)
          _ <- ZIO.fromEither(budget.validate)
          _ <- ZIO
            .fail(YallmoError.InvalidMessage("Backend-selected execution requires an explicit Scalamode ToolCall"))
            .when(scalamodeExecutor.nonEmpty && !(input match {
              case MessagePayload.ToolCall(call) => call.name == FunctionKey.scalamode
              case _                             => false
            }))
          result <- input match {
            case MessagePayload.ToolCall(call) =>
              for {
                _ <- ZIO.fromEither(call.validate.left.map(YallmoError.InvalidMessage.apply))
                context <- if resolved then ZIO.succeed(staticContext) else agent.configuredContext(staticContext)
                executable = ReadSkillTool.executableContext(context, functions.values)
                result <- executeAction(
                  agent,
                  call,
                  executable,
                  RunContext(Chunk(input), executionId = Some(executionId)),
                  scalamodeExecutor
                )
              } yield InvocationOutput(result.messages.head, blobs = result.blobs)
            case _: MessagePayload.Reasoning =>
              ZIO.fail(
                YallmoError.InvalidMessage("Provider continuations are server-owned; submit a Context summary instead")
              )
            case _ =>
              for {
                context <- if resolved then ZIO.succeed(staticContext) else agent.configuredContext(staticContext)
                executable = ReadSkillTool.executableContext(context, functions.values)
                turn <- agent.next(AgentTask(input.contentStr), executable, RunContext(Chunk(input), Some(executionId)))
                _ <- ZIO
                  .fromEither(turn.messagesWithCalls(Chunk.empty))
                  .tapError(_ => InferenceMetadata.logUnstored(turn.inference))
                result <- (turn.decision match {
                  case AgentDecision.FinalAnswer(_)
                      if turn.output.size == 1 &&
                        turn.output.head.isInstanceOf[MessagePayload.AudioAttachment] =>
                    ZIO.succeed(InvocationOutput(turn.output.head, turn.inference, turn.blobs))
                  case AgentDecision.FinalAnswer(text) if text.trim.nonEmpty =>
                    val answer = turn.output.reverseIterator
                      .collectFirst {
                        case assistant: MessagePayload.Assistant if assistant.text == text => assistant
                      }
                      .getOrElse(MessagePayload.Assistant(text))
                    ZIO.succeed(InvocationOutput(answer, turn.inference, turn.blobs))
                  case AgentDecision.FinalAnswer(_) =>
                    ZIO.fail(YallmoError.InvalidAgentDecision("Agent invocation must return a non-blank answer"))
                  case AgentDecision.Actions(_) =>
                    ZIO.fail(YallmoError.InvalidAgentDecision("Agent actions require Orchestrator.submit"))
                }).tapError(_ => InferenceMetadata.logUnstored(turn.inference))
              } yield result
          }
        } yield result).timeoutFail(YallmoError.AgentTimedOut(budget.timeout))(budget.timeout)
    }

  private def runAccepted(
      agent: AgentInstance[R],
      task: AgentTask,
      staticContext: StaticContext[R],
      budget: AgentBudget,
      history: ManagedHistory,
      resolved: Boolean,
      cacheKey: Option[CacheKey]
  ): ZIO[R, YallmoError, AgentTurnResult] =
    ZIO.logAnnotate(AgentRunner.LogAnnotationKey, runnerId.toString) {
      val execute =
        ZIO
          .fromEither(budget.validate)
          .flatMap { _ =>
            for
              effectiveContext <-
                if resolved then ZIO.succeed(staticContext) else agent.configuredContext(staticContext)
              executionId <- ZIO.succeed(ExecutionId.fresh)
              turnCount <- Ref.make(0)
              actionCount <- Ref.make(0)
              agentRun <- runLoop(
                agent,
                task,
                ReadSkillTool.executableContext(effectiveContext, functions.values),
                budget,
                turnCount,
                actionCount,
                history,
                executionId,
                cacheKey
              )
            yield agentRun
          }

      // Race only the wait. Inherit the worker's diagnostics here, not in the timeout race's child fiber (which
      // loses them on failure). Cancellation still waits for cleanup before OrchestratorLive.finish closes the journal.
      val bounded = ZIO.uninterruptibleMask { restore =>
        restore(execute).fork.flatMap { worker =>
          restore(worker.await.timeoutFail(YallmoError.AgentTimedOut(budget.timeout))(budget.timeout))
            .ensuring(worker.interrupt *> worker.inheritAll)
            .flatMap(exit => ZIO.suspendSucceed(exit))
        }
      }
      ZIO.logDebug(s"AgentRunner started") *>
        bounded.tapBoth(
          error => ZIO.logError(s"AgentRunner failed: ${error.getMessage}"),
          _ => ZIO.logDebug(s"AgentRunner completed")
        )
    }

  private def runLoop(
      agent: AgentInstance[R],
      task: AgentTask,
      staticContext: StaticContext[R],
      budget: AgentBudget,
      turnCount: Ref[Int],
      actionCount: Ref[Int],
      history: ManagedHistory,
      executionId: ExecutionId,
      cacheKey: Option[CacheKey]
  ): ZIO[R, YallmoError, AgentTurnResult] =
    for
      turn <- turnCount.updateAndGet(_ + 1)
      _ <- ZIO.fail(YallmoError.TurnLimitExceeded(budget.maxTurns)).when(turn > budget.maxTurns)
      original <- history.snapshot
      snapshot = RunContext(
        MessagePayload.Directive.withLatestRendering(original.map(_.payload)),
        Some(executionId),
        cacheKey
      )
      initialHead = original.lastOption.map(_.id)
      work <- Ref.make(initialHead)
      // Only explicit reads by THIS program refresh its work fence; tools retain their own fence.
      view = new ManagedHistory {
        def initialMessages: UIO[Chunk[Message]] = history.initialMessages
        def messages: UIO[Chunk[Message]] = history.snapshot.flatMap { messages =>
          work.set(messages.lastOption.map(_.id)).as(messages)
        }
        def rebase(base: MessageId, head: MessageId, onto: Option[MessageId]): IO[YallmoError, Chunk[Message]] =
          history.rebase(base, head, onto)
        private[orchestration] def snapshot: UIO[Chunk[Message]] = history.snapshot
        private[orchestration] def append(payloads: Seq[MessagePayload]): IO[YallmoError, Unit] =
          ZIO.foreachDiscard(payloads)(AgentRunner.validateExternalPayload) *>
            history.append(payloads)
        private[orchestration] def appendAt(
            payloads: Seq[MessagePayload],
            expectedParent: Option[MessageId]
        ): IO[YallmoError, Option[MessageId]] =
          ZIO.foreachDiscard(payloads)(AgentRunner.validateExternalPayload) *>
            history.appendAt(payloads, expectedParent)
      }
      _ <- checkHead(history, initialHead)
      agentTurn <- agent.nextManaged(task, staticContext, snapshot, view)
      fence <- work.get
      result <- agentTurn.decision match
        case AgentDecision.FinalAnswer(text) =>
          for
            generated <- ZIO
              .fromEither(agentTurn.messagesWithCalls(Chunk.empty))
              .tapError(_ => InferenceMetadata.logUnstored(agentTurn.inference))
            _ <- history.appendGeneratedAt(generated, fence, agentTurn.inference, agentTurn.blobs)
            finalSnapshot <- history.messages.map(messages =>
              RunContext(messages.map(_.payload), executionId = Some(executionId), cacheKey = cacheKey)
            )
          yield AgentTurnResult(AgentResult(agent.id, text), finalSnapshot)
        case AgentDecision.Actions(actions) =>
          if actions.isEmpty then ZIO.fail(YallmoError.EmptyActionBatch(agent.id))
          else
            for
              current <- history.snapshot
              _ <- checkHead(history, fence)
              preparedActions <- prepareActions(actions, WorkspaceContext.fromHistory(current.map(_.payload)))
              generated <- ZIO
                .fromEither(agentTurn.messagesWithCalls(preparedActions))
                .tapError(_ => InferenceMetadata.logUnstored(agentTurn.inference))
              _ <- ZIO
                .fail(YallmoError.InvalidAgentDecision("Function call ID already exists in history"))
                .when(current.exists(_.payload match {
                  case MessagePayload.ToolCall(call) => preparedActions.exists(_.id == call.id)
                  case _                             => false
                }))
                .tapError(_ => InferenceMetadata.logUnstored(agentTurn.inference))
              _ <- executeActions(
                agent,
                preparedActions,
                staticContext,
                budget,
                actionCount,
                history,
                history.appendGeneratedAt(generated, fence, agentTurn.inference, agentTurn.blobs),
                executionId,
                cacheKey
              )
              result <- runLoop(
                agent,
                task,
                staticContext,
                budget,
                turnCount,
                actionCount,
                history,
                executionId,
                cacheKey
              )
            yield result
    yield result

  private def prepareActions(
      actions: Chunk[LlmAction],
      current: WorkspaceContext
  ): UIO[Chunk[FunctionCall]] =
    ZIO.foreach(actions) { case LlmAction.CallExternalFunction(call) =>
      val callId = call.callId match {
        case Some(id) => ZIO.succeed(id)
        case None     => Random.nextUUID.map(uuid => FunctionCallId.unsafe(s"call-$uuid"))
      }
      callId.map { id =>
        val workspace = functions.get(call.functionKey).fold(WorkspaceContext.Here)(_.workspaceFor(current))
        FunctionCall(id, call.functionKey, call.argumentsJson, workspace = workspace)
      }
    }

  /** Only this runner's acknowledged appends advance the batch cursor. A cancelled invocation may have taken effect
    * even though it never returned a result.
    */
  private final case class BatchProgress(
      head: Option[MessageId],
      completed: Int = 0,
      attempting: Boolean = false,
      workspaceChangeAttempted: Boolean = false
  )

  private final case class ActionResult(
      messages: Chunk[MessagePayload],
      workspaceChangeAttempted: Boolean,
      blobs: Chunk[Blob] = Chunk.empty
  )

  private def executeActions(
      agent: AgentInstance[R],
      actions: Chunk[FunctionCall],
      staticContext: StaticContext[R],
      budget: AgentBudget,
      actionCount: Ref[Int],
      history: ManagedHistory,
      acceptBatch: IO[YallmoError, Option[MessageId]],
      executionId: ExecutionId,
      cacheKey: Option[CacheKey]
  ): ZIO[R, YallmoError, Unit] =
    // Managed appends only update the in-memory journal and enqueue persistence. Never mask the tool itself.
    ZIO.uninterruptibleMask { restore =>
      for {
        head <- acceptBatch
        progress <- Ref.make(BatchProgress(head))
        _ <- ZIO
          .foreachDiscard(actions) { action =>
            for
              before <- progress.get
              _ <- restore(checkHead(history, before.head))
              count <- actionCount.updateAndGet(_ + 1)
              _ <- ZIO
                .fail(YallmoError.ActionLimitExceeded(budget.maxActions))
                .when(count > budget.maxActions && !before.workspaceChangeAttempted)
              // Never guess a dependent destination. Every call after the first attempted change needs a fresh batch.
              result <-
                if before.workspaceChangeAttempted then {
                  val error =
                    YallmoError.InvalidAgentDecision(
                      "Skipped after attempted workspace change; request a fresh tool batch using the recorded selection before retrying"
                    )
                  ZIO.succeed(
                    ActionResult(
                      Chunk(toolMessage(action, ExternalFunctionResult(toolErrorOutput(error)), None)),
                      workspaceChangeAttempted = true
                    )
                  )
                } else
                  history.snapshot.flatMap { current =>
                    progress.set(before.copy(attempting = true)) *> restore(
                      executeAction(
                        agent,
                        action,
                        staticContext,
                        RunContext(current.map(_.payload), executionId = Some(executionId), cacheKey = cacheKey)
                      )
                    )
                  }
              // Advance only from our own atomic append; stale completed work keeps its original parent.
              next <- history.appendGeneratedAt(result.messages, before.head, None, result.blobs)
              _ <- progress.set(
                BatchProgress(next, before.completed + 1, workspaceChangeAttempted = result.workspaceChangeAttempted)
              )
            yield ()
          }
          .onError(_ => progress.get.flatMap(closeBatch(history, actions, _)))
      } yield ()
    }

  private def closeBatch(history: ManagedHistory, actions: Chunk[FunctionCall], progress: BatchProgress): UIO[Unit] =
    ZIO
      .suspendSucceed {
        val pending = actions.drop(progress.completed)
        val outputs = pending.zipWithIndex.map { case (action, index) =>
          val error =
            if index == 0 && progress.attempting then
              toolErrorOutput(
                "ToolOutcomeUndetermined",
                "Outcome undetermined. The tool may have run. Verify external state before retrying."
              )
            else toolErrorOutput("ToolSkipped", "Skipped: the batch stopped before this tool was started.")
          toolMessage(action, ExternalFunctionResult(error), None)
        }
        // Do not publish even synthetic results after a rebase. appendAt also fences a change after the check.
        (checkHead(history, progress.head) *> history.appendAt(outputs, progress.head)).when(outputs.nonEmpty).unit
      }
      .catchAllCause { _ =>
        val pending = actions.drop(progress.completed)
        val calls = pending.take(32).map(c => ToolExchangeLog.call(c.id, c.name)).mkString(",")
        ZIO.logError(
          s"Tool batch cleanup failed outcome=failed runner=$runnerId expectedHead=${progress.head} pending=${pending.size} calls=$calls"
        )
      }

  private def checkHead(history: ManagedHistory, expectedHead: Option[MessageId]): IO[YallmoError, Unit] =
    history.snapshot.flatMap(messages =>
      ZIO
        .fail(YallmoError.InvalidAgentDecision("History changed before work; stale decision stopped"))
        .unless(messages.lastOption.map(_.id) == expectedHead)
        .unit
    )

  private def executeAction(
      agent: AgentInstance[R],
      functionCall: FunctionCall,
      staticContext: StaticContext[R],
      current: RunContext,
      scalamodeExecutor: Option[ScalaExecutor] = None
  ): ZIO[R, YallmoError, ActionResult] = {
    val call = ExternalFunctionCall(functionCall.name, functionCall.argumentsJson, Some(functionCall.id))
    val execute =
      ZIO
        .fromOption(staticContext.functions.find(_.name == call.functionKey))
        .orElseFail(YallmoError.ToolUnavailableToAgent(agent.id, call.functionKey))
        .flatMap { definition =>
          val arguments =
            if call.functionKey == SkillsToolDefinition.SearchSkills then
              fmgp.yallmo.skill.SkillSearchArguments.decode(call.argumentsJson).map(_ => ())
            else Right(())
          ZIO.fromEither(arguments).mapError(YallmoError.InvalidToolArguments(call.functionKey, _)) *>
            ZIO
              .fromEither(FunctionToolDefinition.validateArgument(call.argumentsJson, definition.inputSchema))
              .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
        }
        .zipRight(
          ZIO
            .fromOption(functions.get(call.functionKey))
            .orElseFail(YallmoError.UnknownTool(call.functionKey))
            .flatMap { function =>
              scalamodeExecutor match {
                case None =>
                  val selected = function match {
                    case reader: ReadSkillTool   => reader.narrow(staticContext.skills)
                    case search: SkillSearchTool => search.narrow(staticContext.skills)
                    case other                   => other
                  }
                  selected.executeAt(call, functionCall.workspace)
                case Some(executor) =>
                  ZIO
                    .fromOption(
                      ScalamodeFunction
                        .from(function)
                        .flatMap(_.withExecutionEnvironment(executor.executionEnvironment, executor))
                    )
                    .orElseFail(
                      YallmoError.ToolExecutionFailed(
                        call.functionKey,
                        "Selected Scalamode implementation does not support execution environment selection",
                        new UnsupportedOperationException("executor rebinding unsupported")
                      )
                    )
                    .flatMap(_.executeAt(call, functionCall.workspace))
              }
            }
        )

    val selected = scalamodeExecutor
      .map(_.executionEnvironment)
      .orElse(
        functions.get(call.functionKey).flatMap(ScalamodeFunction.from).flatMap(_.executionEnvironment)
      )
    execute
      .provideSomeEnvironment[R](_.add[RunContext](current))
      .tap {
        case ExternalFunctionResult.SkillsLoaded(skills) if call.functionKey == SkillsToolDefinition.ReadSkill =>
          ZIO.foreachDiscard(current.loadedSkills.filter(skills.contains)) { ref =>
            ZIO.logWarning(s"readSkill reloaded a skill already present in the current context: ${ref.value}")
          }
        case _ => ZIO.unit
      }
      .flatMap {
        case value: ExternalFunctionResult.FileEdited if call.functionKey == FilesystemWriteToolDefinition.Edit =>
          ZIO
            .fromEither(FileEdited(functionCall.id, value.path, value.edits, functionCall.workspace).validate)
            .mapError(YallmoError.InvalidAgentDecision.apply)
            .as(value)
        case _: ExternalFunctionResult.FileEdited =>
          ZIO.fail(YallmoError.InvalidAgentDecision("Only edit may return a FileEdited result"))
        case _ if call.functionKey == FilesystemWriteToolDefinition.Edit =>
          ZIO.fail(YallmoError.InvalidAgentDecision("A successful edit must return a FileEdited result"))
        case _: ExternalFunctionResult.BloodCode if call.functionKey != FunctionKey.bloodcode =>
          ZIO.fail(YallmoError.InvalidAgentDecision("Only BloodCode may return a Blood build"))
        case _: ExternalFunctionResult.WorkspaceChanged if !RemoteToolDefinition.changesWorkspace(call.functionKey) =>
          ZIO.fail(YallmoError.InvalidAgentDecision("Only selection controls may change workspace"))
        case output @ ExternalFunctionResult.WorkspaceChanged(_, next)
            if call.functionKey == WorkspaceToolDefinition.Cwd =>
          // Even a custom cwd implementation cannot connect, disconnect or switch machines.
          (WorkspaceContext.fromHistory(current.messages), next) match {
            case (WorkspaceContext.Here | WorkspaceContext.Local(_), WorkspaceContext.Local(_)) => ZIO.succeed(output)
            case (WorkspaceContext.SSH(before, _), WorkspaceContext.SSH(after, _))
                if before == after && agent.capabilities.allowsTool(RemoteToolDefinition.name) =>
              ZIO.succeed(output)
            case _ => ZIO.fail(YallmoError.InvalidAgentDecision("cwd cannot change workspace machine"))
          }
        case output => ZIO.succeed(output)
      }
      .fold(
        error =>
          ActionResult(
            Chunk(toolMessage(functionCall, ExternalFunctionResult(toolErrorOutput(error)), selected)),
            RemoteToolDefinition.changesWorkspace(call.functionKey)
          ),
        output => {
          val result = Chunk(toolMessage(functionCall, output, selected))
          val (messages, blobs) = output match {
            case ExternalFunctionResult.WorkspaceChanged(_, workspace) =>
              (result :+ MessagePayload.Workspace(workspace), Chunk.empty)
            case ExternalFunctionResult.BloodCode(_, _, blobs) => (result, blobs)
            case _                                             => (result, Chunk.empty)
          }
          ActionResult(messages, RemoteToolDefinition.changesWorkspace(call.functionKey), blobs)
        }
      )
  }

  private def toolMessage(
      call: FunctionCall,
      result: ExternalFunctionResult,
      selected: Option[ScalaExecutionEnvironment]
  ): MessagePayload = {
    val output = (call.name, result) match {
      case (FunctionKey.scalamode, value: ExternalFunctionResult.ScalaMode) =>
        ScalaModeOutput(
          call.id,
          value.result,
          value.logs,
          value.exitCode,
          value.truncated,
          value.compilationTime,
          value.executionTime,
          value.totalTime,
          value.executionSetupTime,
          value.executionEnvironment
        )
      case (FunctionKey.scalamode, other) =>
        ScalaModeOutput(call.id, ScalaModeResult.Executed(other.text), exitCode = 1, executionEnvironment = selected)
      case (FunctionKey.bloodcode, ExternalFunctionResult.BloodCode(text, artifact, _)) =>
        BloodCodeOutput(call.id, text, call.workspace, artifact)
      case (FunctionKey.bloodcode, other) =>
        BloodCodeOutput(call.id, other.text, call.workspace, artifact = None)
      case (SkillsToolDefinition.ReadSkill, ExternalFunctionResult.SkillsLoaded(skills)) =>
        SkillLoaded(call.id, skills)
      case (FilesystemWriteToolDefinition.Edit, ExternalFunctionResult.FileEdited(path, edits)) =>
        FileEdited(call.id, path, edits, call.workspace)
      case (_, other) => FunctionGenericOutput(call.id, call.name, other.text, workspace = call.workspace)
    }
    MessagePayload.ToolOutput(output)
  }

  private def toolErrorOutput(error: YallmoError): String =
    toolErrorOutput(error.getClass.getSimpleName.stripSuffix("$"), error.getMessage)

  private def toolErrorOutput(kind: String, message: String): String =
    ujson.write(ujson.Obj("error" -> ujson.Obj("kind" -> kind, "message" -> message)))
}

object AgentRunner {

  /** Check new submissions and agent writes, never trusted history being replayed. */
  private[orchestration] def validateExternalPayload(payload: MessagePayload): IO[YallmoError, Unit] =
    payload match {
      case _: MessagePayload.Workspace =>
        ZIO.fail(YallmoError.InvalidMessage("Workspace changes are runner-owned"))
      case _: MessagePayload.Directive => ZIO.fail(YallmoError.InvalidMessage("Directives are application-owned"))
      case _                           => rejectExternalToolResult(payload)
    }

  private[orchestration] def rejectExternalToolResult(payload: MessagePayload): IO[YallmoError, Unit] =
    payload match {
      case MessagePayload.ToolOutput(_: FileEdited) =>
        ZIO.fail(YallmoError.InvalidMessage("FileEdited results are runner-owned"))
      case MessagePayload.ToolOutput(output: BloodCodeOutput) if output.artifact.nonEmpty =>
        ZIO.fail(YallmoError.InvalidMessage("Blood build artifacts are runner-owned"))
      case _ => ZIO.unit
    }

  /** Configured execution consumes a complete generation. bindAccepted is evaluated on each execution entry (including
    * branches) from accepted ManagedHistory, for runtime binding and a fresh prompt snapshot. Per-call routing still
    * resolves history again for each prepared batch, independently of this run-start snapshot.
    */
  def execution(
      agent: ResolvedAgent,
      requestProgram: AgentInstance[Any] => AgentInstance[Any] = identity,
      bindAccepted: (ResolvedAgent, WorkspaceContext) => UIO[ResolvedAgent] = (agent, _) => ZIO.succeed(agent)
  ): AgentExecution[Any] =
    new AgentExecution[Any] {
      val agentId: AgentId = agent.id
      private[orchestration] def run(task: AgentTask, history: ManagedHistory, cacheKey: Option[CacheKey]) =
        for {
          accepted <- history.snapshot
          bound <- bindAccepted(agent, WorkspaceContext.fromHistory(accepted.map(_.payload)))
          result <- new AgentRunner[Any](bound.functions.map(tool => tool.definition.name -> tool).toMap)
            .executionWithContext(requestProgram(bound.program), bound.context, bound.budget, resolved = true)
            .run(task, history, cacheKey)
        } yield result
    }

  def invocation(agent: ResolvedAgent, scalamodeExecutor: Option[ScalaExecutor] = None): AgentInvocation[Any] =
    agent.adapter match {
      case direct: AgentInvocation[?] if scalamodeExecutor.isEmpty =>
        direct.asInstanceOf[AgentInvocation[Any]]
      case _ =>
        new AgentRunner[Any](agent.functions.map(tool => tool.definition.name -> tool).toMap)
          .invocationWithContext(agent.program, agent.context, agent.budget, resolved = true, scalamodeExecutor)
    }

  val LogAnnotationKey = "agentRunnerId"
}
