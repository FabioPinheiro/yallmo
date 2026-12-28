package fmgp.yallmo.server.application

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor

import fmgp.yallmo.{LlmDebugCapture, LlmProviderPayloadDebug}
import fmgp.yallmo.model.{
  AgentId,
  AudioAgent,
  ClientCapabilities,
  Message,
  MessageId,
  MessagePayload,
  UserId,
  WorkspaceContext,
  YallmoError
}
import fmgp.yallmo.model.llm.{AgentTurnRequest, ProviderContinuation}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.tool.RepositoryChangesToolDefinition
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, NoSuchFileException, Path, StandardOpenOption}
import scala.collection.immutable.VectorMap
import zio.*
import zio.json.*
import zio.json.ast.Json

/** Server-facing execution service over one shared [[ServerApplication]], not a configuration value or another agent
  * runtime.
  *
  * Created by [[ServerApplication.open]] for the standalone server. RPC handlers use this service rather than
  * assembling runners or submitting directly to core orchestration. It adds:
  *   - Request policy: author registration, same-session Busy rejection, optional expected-head checks, and
  *     provider-continuation reset/agent-switch policy for session submissions.
  *   - Execution ownership: submissions, branch submissions and invocations run in the application's child scope.
  *     Disconnect or caller interruption abandons only the response wait; shutdown stops and finalizes the work before
  *     startup resources and the storage lease are released.
  *   - Server integration: sanitized JSON-RPC errors/outcomes, bounded session request-capture lookup, and access to
  *     provider administration.
  *
  * Agent construction/caching remains in the application's catalog, the decision/tool loop in AgentRunner, and
  * prompt/transcript persistence in OrchestratorLive. The in-flight set is session-submission admission, not a global
  * execution lock. Human registration is trusted authorship metadata, not authentication. This service retains no
  * full-result registry and provides no cancellation, replay or exactly-once guarantee. An optional bounded status-only
  * registry lets authenticated browsers recover submission status after a connection loss.
  *
  * @param application
  *   shared catalog, tools and orchestration storage used by every operation
  * @param workspace
  *   canonical startup workspace; does not replace configured agent filesystem roots
  * @param providers
  *   server-owned provider catalog/login operations, including credential persistence and live activation
  * @param scope
  *   child execution scope that outlives individual connection waits but not the application
  * @param inFlight
  *   session IDs with an admitted submission; overlapping submissions fail Busy rather than queue
  * @param continuations
  *   per-session selected agent and opaque continuation identities excluded from provider requests, not stored history
  * @param requestCaptures
  *   bounded in-memory index of latest captured request paths per session; not a durable execution journal
  * @param recovery
  *   bounded authenticated-user status lookup for tracked submissions; never a full-result or replay ledger
  * @param debugDirectory
  *   destination for provider captures; standalone servers use the storage root's logs/debug directory
  */
final class ServerExecutionService private[application] (
    val application: ServerApplication,
    val workspace: Path,
    val providers: ProviderAdministration,
    scope: Scope,
    inFlight: Ref[Set[SessionId]],
    continuations: Ref[Map[SessionId, (AgentId, Set[ProviderContinuation])]],
    requestCaptures: Ref[VectorMap[SessionId, Path]],
    recovery: TurnRecoveryRegistry,
    debugDirectory: Path = Path.of("debug")
) {

  /** Live work is a child of this application and the browser connection, never detached chat execution. */
  private[server] def openLiveAudio: UIO[application.liveAudio.Connection] =
    application.liveAudio.open.provideEnvironment(ZEnvironment(scope))

  private val MaxCapturedSessions = 128

  /** Apply caller policy to a copy of the cached agent selection, before advertising or binding tools. The transport
    * supplies the grant from the authenticated account, never the claimed author or saved history.
    */
  private[server] def resolveForCaller(
      agentId: AgentId,
      allowGitCommit: Boolean,
      scalamodeOverride: Option[ScalaExecutor] = None
  ): IO[YallmoError, ResolvedAgent] =
    application.resolve(agentId, scalamodeOverride).map { selection =>
      if allowGitCommit then selection else selection.withoutFunction(RepositoryChangesToolDefinition.Commit)
    }

  /** Preview a fresh default workspace context without inference, history writes or tool execution. Uses the same
    * final-input projection as native model requests; schemas remain separate from the instruction text.
    */
  private[server] def inspectInstructions(
      agentId: AgentId,
      allowGitCommit: Boolean
  ): IO[YallmoError, AgentsInstructions.Result] =
    for {
      selection <- resolveForCaller(agentId, allowGitCommit)
      bound <- application.bindAccepted(selection, WorkspaceContext.Here)
    } yield {
      val instructions = bound.settings.fold("") { settings =>
        AgentTurnRequest(
          model = settings.model,
          input = Seq(MessagePayload.Instructions(bound.systemPrompt)),
          tools = bound.context.functions,
          skills = bound.context.skills
        ).modelInput
          .collect { case MessagePayload.Instructions(text) => text }
          .mkString("\n\n")
      }
      AgentsInstructions.Result(instructions, ToolsList.from(bound.context.tools))
    }

  /** Admits a session turn, resolves its agent, checks request policy and delegates prompt acceptance to orchestration.
    *
    * The application owns execution even if the caller stops waiting. Accepted input is not rolled back on later
    * failure; uncertain outcomes require inspecting saved history, not automatically resubmitting the prompt. Branch
    * submissions and single-message invocations use their own entry points and do not share this session gate.
    */
  def submit(
      author: AgentId,
      target: TurnSubmit.Target,
      agentId: AgentId,
      prompt: String,
      expectedHead: Option[MessageId] = None,
      resetContinuation: Boolean = false,
      recoveryKey: Option[(UserId, String)] = None,
      clientCapabilities: Option[ClientCapabilities] = None,
      allowGitCommit: Boolean = false
  ): IO[JsonRpc.Error, TurnOutcome] = ZIO.suspendSucceed {
    val sessionId = target match {
      case TurnSubmit.Target.Existing(id) => id
      case TurnSubmit.Target.New(name)    => name.getOrElse(SessionId.fresh())
    }
    val execution = withSessions(Set(sessionId)) {
      for {
        binding <- checked(resolveForCaller(agentId, allowGitCommit))
        _ <- ZIO
          .fail(JsonRpc.Error.InvalidParams)
          .when(target.isInstanceOf[TurnSubmit.Target.New] && expectedHead.nonEmpty)
        _ <- checked(application.registerUser(author))
        previous <- target match {
          case _: TurnSubmit.Target.Existing => checked(application.master.loadSession(sessionId))
          case _: TurnSubmit.Target.New      =>
            checked(application.master.createSession(sessionId, Chunk(author, agentId)))
        }
        _ <- ZIO
          .fail(JsonRpc.Error(ErrorCode.Conflict, "Session head changed"))
          .when(expectedHead.exists(head => !previous.messages.lastOption.exists(_.id == head)))
        runner <- sessionExecution(sessionId, binding, previous.messages, resetContinuation)
        outcome <- captureRequest(sessionId)(
          application.master
            .submit(
              sessionId,
              author,
              AgentTask(prompt),
              runner,
              clientCapabilities
            )
            .tapError(failure => ZIO.logErrorCause("Session execution failed", Cause.fail(failure.error)))
            .fold(
              failure => {
                val state = SessionState.from(failure.acceptedSession.getOrElse(previous))
                state.toolRecovery match {
                  case Some(issue)
                      if failure.acceptedSession.isEmpty && failure.error.isInstanceOf[YallmoError.InvalidMessage] =>
                    TurnOutcome.Failed(
                      PromptAcceptance.NotAccepted,
                      Some(state),
                      ApplicationError("tool_exchange", issue.guidance)
                    )
                  case _ =>
                    TurnOutcome.Failed(
                      if failure.acceptedSession.nonEmpty then PromptAcceptance.Accepted
                      else PromptAcceptance.Unknown,
                      Some(if failure.acceptedSession.isDefined then state else state.copy(toolRecovery = None)),
                      ExecutionFailure.applicationError(
                        failure.error,
                        ApplicationError("execution_failed", "Execution failed; refresh session before continuing")
                      )
                    )
                }
              },
              turn =>
                TurnOutcome.Succeeded(
                  SessionState.from(turn.session),
                  turn.result
                )
            )
        )
      } yield outcome
    }
    owned {
      recoveryKey match {
        case Some((owner, id)) => recovery.track(owner, id)(execution)
        case None              => execution
      }
    } { cause =>
      cause.failureOption match {
        case Some(error) if cause.defects.isEmpty && !cause.isInterrupted => ZIO.fail(error)
        case _                                                            =>
          application.master.loadSession(sessionId).exit.map { snapshot =>
            TurnOutcome.Failed(
              PromptAcceptance.Unknown,
              snapshot.toEither.toOption.map(uncertainState),
              ApplicationError("execution_unknown", "Execution outcome unknown; refresh session before continuing")
            )
          }
      }
    }

  }

  /** The RPC layer validates the acting identity, but no user is enrolled or appended by generation. Admission covers
    * both sessions before inspecting history. Continue checks the client's observed head; regeneration selects a saved
    * answer independently of that head and explicitly forks at its original prompt before generating in the target.
    */
  def generate(
      source: SessionId,
      mode: TurnGenerate.Mode,
      expectedHead: MessageId,
      agentId: AgentId,
      recoveryKey: Option[(UserId, String)] = None,
      allowGitCommit: Boolean = false
  ): IO[JsonRpc.Error, GenerationOutcome] = ZIO.suspendSucceed {
    val target = mode match {
      case TurnGenerate.Mode.Continue      => source
      case _: TurnGenerate.Mode.Regenerate => SessionId.fresh()
    }
    val execution = withSessions(Set(source, target)) {
      for {
        previous <- checked(application.master.loadSession(source))
        context <- ZIO
          .fromEither(mode match {
            case TurnGenerate.Mode.Continue =>
              if !previous.ref.head.contains(expectedHead) then
                Left(YallmoError.SessionHeadConflict(source, Some(expectedHead), previous.ref.head))
              else GenerationContext.continueFrom(previous)
            case TurnGenerate.Mode.Regenerate(answer) => GenerationContext.forAnswer(previous, answer)
          })
          .mapError {
            case _: YallmoError.InvalidMessage =>
              JsonRpc.Error(ErrorCode.Rejected, "Saved history is not eligible for this generation")
            case error => checkedError(error)
          }
        binding <- checked(resolveForCaller(agentId, allowGitCommit))
        prepared <- mode match {
          case TurnGenerate.Mode.Continue           => ZIO.succeed(previous)
          case TurnGenerate.Mode.Regenerate(answer) =>
            for {
              forked <- checked(application.master.fork(context.promptId, target))
              titled <- checked(
                application.master.updateSessionInfo(
                  target,
                  forked.meta.fold(0L)(_.revision),
                  Some(
                    forked.info.getOrElse(SessionInfo()).copy(title = Some(s"regenerate-${MessageId.value(answer)}"))
                  )
                )
              )
            } yield titled
        }
        runner <- sessionExecution(target, binding, prepared.messages, reset = source != target)
        outcome <- captureRequest(target)(
          application.master
            .generate(target, runner)
            .foldZIO(
              failure =>
                failure.acceptedSession.orElse(Option.when(source != target)(prepared)) match {
                  case None          => checked(ZIO.fail(failure.error))
                  case Some(session) =>
                    ZIO.succeed(
                      GenerationOutcome.Failed(
                        Some(SessionState.from(session)),
                        ExecutionFailure.applicationError(
                          failure.error,
                          ApplicationError("execution_failed", "Generation failed; refresh session before continuing")
                        )
                      )
                    )
                },
              turn => ZIO.succeed(GenerationOutcome.Succeeded(SessionState.from(turn.session), turn.result))
            )
        )
      } yield outcome
    }
    owned[GenerationOutcome] {
      recoveryKey match {
        case Some((owner, id)) => recovery.track(owner, id)(execution)
        case None              => execution
      }
    } { cause =>
      cause.failureOption match {
        case Some(error) if cause.defects.isEmpty && !cause.isInterrupted => ZIO.fail(error)
        case _                                                            =>
          application.master.loadSession(target).exit.map { snapshot =>
            GenerationOutcome.Failed(
              snapshot.toEither.toOption.map(uncertainState),
              ApplicationError("execution_unknown", "Generation outcome unknown; refresh session before continuing")
            )
          }
      }
    }
  }

  // An uncertain terminal reply is not a recovery observation. Reconcile ownership and reload the saved head first.
  private def uncertainState(session: Session): SessionState = SessionState.from(session).copy(toolRecovery = None)

  /** Reads consult the application owner's gate, not connection-local turn status. Never interpret a live batch as a
    * historical gap. The hint is advisory: another turn may start immediately after this observation.
    */
  private[server] def sessionSnapshot(session: Session): UIO[SessionSnapshot] =
    inFlight.get
      .map(ids => SessionSnapshot.from(session, ids.contains(session.id)))
      .tap(snapshot => ToolRecoveryDiagnostics.detected(session, snapshot.toolRecovery))

  private[server] def sessionState(session: Session): UIO[SessionState] =
    inFlight.get
      .map(ids => SessionState.from(session, ids.contains(session.id)))
      .tap(state => ToolRecoveryDiagnostics.detected(session, state.toolRecovery))

  /** A recovery must be confirmed for the exact saved path. Neither a generic head edit nor a client-supplied ancestor
    * can bypass eligibility. The storage CAS still fences writers outside this application's admission gate.
    */
  private[server] def moveSessionHead(request: SessionsMoveHead.Params): IO[JsonRpc.Error, Session] = {
    val confirmed = request.confirmRecovery.contains(true)
    val id = request.sessionId
    for {
      _ <- ToolRecoveryDiagnostics.requested(request).when(confirmed)
      // Preserve only safe diagnostic fields for the finalizer, including when admission or storage fails.
      details <- Ref.make(Option.empty[String])
      moved <- withHeadMove(id) {
        for {
          current <- application.master.loadSession(id).mapError(checkedError)
          _ <- ZIO
            .fail(JsonRpc.Error(ErrorCode.Conflict, "Session head changed; reload before reviewing again"))
            .unless(current.ref.head == request.expectedHead)
          status = ToolRecovery.from(current, active = false)
          _ <- ZIO.foreachDiscard(status)(issue => details.set(Some(ToolRecoveryDiagnostics.details(current, issue))))
          allowed = status match {
            case None                             => !confirmed
            case Some(point: ToolRecovery.Rewind) => confirmed && point.targetHead == request.head
            case _                                => false
          }
          _ <- ZIO
            .fail(
              JsonRpc.Error(
                ErrorCode.Rejected,
                status match {
                  case Some(_: ToolRecovery.Rewind) => "Confirm the exact recovery point after reviewing the session."
                  case Some(issue)                  => issue.guidance
                  case None                         => "No missing tool result at this head. Reload the session."
                }
              )
            )
            .unless(allowed)
          session <- application.master.moveSessionHead(id, request.expectedHead, request.head).mapError(checkedError)
        } yield session
      }.onExit(exit =>
        details.get.flatMap { fields =>
          ToolRecoveryDiagnostics.finished(request, fields.getOrElse(""), exit).when(confirmed || fields.isDefined).unit
        }
      )
    } yield moved
  }

  /** A head move can import another session's provider state. Invalidate the binding on success or an uncertain outcome
    * (including disconnect), before releasing admission.
    */
  private def withHeadMove(id: SessionId)(move: IO[JsonRpc.Error, Session]): IO[JsonRpc.Error, Session] =
    withSessions(Set(id)) {
      move.onExit {
        case Exit.Failure(cause) if cause.failureOption.exists(error => TurnSubmit.isKnownRejection(error.code)) =>
          ZIO.unit
        case _ => continuations.update(_ - id)
      }
    }

  private def withSessions[A](ids: Set[SessionId])(effect: IO[JsonRpc.Error, A]): IO[JsonRpc.Error, A] =
    ZIO.acquireReleaseWith(
      inFlight
        .modify { current =>
          if ids.exists(current.contains) then (false, current) else (true, current ++ ids)
        }
        .flatMap(admitted => ZIO.fail(JsonRpc.Error(ErrorCode.Busy, "Session is busy")).unless(admitted))
    )(_ => inFlight.update(_ -- ids))(_ => effect)

  private def sessionExecution(
      sessionId: SessionId,
      binding: ResolvedAgent,
      history: Seq[Message],
      reset: Boolean
  ): UIO[AgentExecution[Any]] =
    for {
      policies <- continuations.get
      excluded = policies.get(sessionId) match {
        case Some((id, values)) if id == binding.id && !reset => values
        case _ => AgentContinuations.continuations(history.map(_.payload))
      }
      _ <- continuations.update(_.updated(sessionId, (binding.id, excluded)))
    } yield AgentRunner.execution(
      binding,
      program => AgentContinuations.withCurrentContinuations(program, 0, Some(excluded)),
      application.bindAccepted
    )

  /** Read-only owner-scoped status; never starts or replays work. */
  private[server] def recoverTurn(owner: UserId, id: String): IO[JsonRpc.Error, TurnRecover.Result] =
    recovery.get(owner, id)

  /** A configured, application-owned managed loop with immutable ancestry and no session publication at all. */
  def submitBranch(
      author: AgentId,
      parent: MessageId,
      agentId: AgentId,
      prompt: String,
      allowGitCommit: Boolean = false
  ): IO[JsonRpc.Error, BranchOutcome] =
    owned {
      for {
        binding <- checked(resolveForCaller(agentId, allowGitCommit))
        _ <- ZIO.fail(JsonRpc.Error.InvalidParams).when(prompt.trim.isEmpty)
        _ <- checked(application.registerUser(author))
        result <- application
          .submitBranch(author, parent, prompt, binding)
          .tapError(failure => ZIO.logErrorCause("Branch execution failed", Cause.fail(failure.error)))
          .foldZIO(
            failure =>
              if failure.acceptance == BranchAcceptance.NotAccepted then
                failure.error match {
                  case _: YallmoError.InvalidMessage =>
                    ZIO.fail(JsonRpc.Error(ErrorCode.Rejected, "Invalid or incomplete branch ancestry"))
                  case error => checked(ZIO.fail(error))
                }
              else
                ZIO.succeed(
                  BranchOutcome.Failed(
                    parent,
                    if failure.acceptance == BranchAcceptance.Accepted then PromptAcceptance.Accepted
                    else PromptAcceptance.Unknown,
                    failure.promptId,
                    failure.head,
                    failure.newMessages.map(MessageSnapshot.from),
                    ExecutionFailure.applicationError(
                      failure.error,
                      ApplicationError(
                        "execution_failed",
                        "Branch execution failed; inspect saved messages before continuing"
                      )
                    )
                  )
                )
            ,
            turn =>
              ZIO.succeed(
                BranchOutcome.Succeeded(
                  parent,
                  turn.promptId,
                  turn.head,
                  turn.result,
                  turn.newMessages.map(MessageSnapshot.from)
                )
              )
          )
      } yield result
    } { cause =>
      cause.failureOption match {
        case Some(error) if cause.defects.isEmpty && !cause.isInterrupted => ZIO.fail(error)
        case _                                                            =>
          ZIO.succeed(
            BranchOutcome.Failed(
              parent,
              PromptAcceptance.Unknown,
              None,
              None,
              Chunk.empty,
              ApplicationError(
                "execution_unknown",
                "Branch outcome unknown; refresh and inspect messages; do not automatically retry"
              )
            )
          )
      }
    }

  /** Single-message configured invocation, never a model/tool loop. The application owns work and the caller owns only
    * its wait. No session, continuation policy or session diagnostic capture is created. Accepted input survives
    * execution failure. Model-requested actions require submit instead.
    */
  def invoke(
      author: AgentId,
      agentId: AgentId,
      input: Message,
      scalamodeExecution: Option[ScalaExecutionEnvironment] = None,
      allowGitCommit: Boolean = false
  ): IO[JsonRpc.Error, Message] =
    owned {
      for {
        _ <- ZIO
          .fail(JsonRpc.Error(ErrorCode.Forbidden, "Message author must match the acting agent"))
          .unless(input.agentId == author)
        _ <- ZIO
          .fail(JsonRpc.Error(ErrorCode.Rejected, "Scalamode execution mode requires an explicit Scalamode ToolCall"))
          .when(scalamodeExecution.nonEmpty && !(input.payload match {
            case MessagePayload.ToolCall(call) => call.name == fmgp.yallmo.tool.FunctionKey.scalamode
            case _                             => false
          }))
        result <- invokeConfigured(author, agentId, input, scalamodeExecution, allowGitCommit)
      } yield result
    }()

  private def invokeConfigured(
      author: AgentId,
      agentId: AgentId,
      input: Message,
      scalamodeExecution: Option[ScalaExecutionEnvironment],
      allowGitCommit: Boolean
  ): IO[JsonRpc.Error, Message] =
    for {
      manual <- ZIO.foreach(scalamodeExecution) {
        case ScalaExecutionEnvironment.JsNode =>
          ZIO
            .fromOption(application.manualJs.executor)
            .orElseFail(JsonRpc.Error(ErrorCode.Rejected, application.manualJs.capabilities.reason))
        case selected => checked(application.scalamodeExecutor(selected))
      }
      binding <- resolveForCaller(agentId, allowGitCommit, manual).catchAll {
        case YallmoError.InvalidConfig(message)
            if manual.nonEmpty && message == "Selected Scalamode implementation does not support execution environment selection" =>
          ZIO.fail(JsonRpc.Error(ErrorCode.Rejected, message))
        case error => checked(ZIO.fail(error))
      }
      _ <- ZIO
        .fail(JsonRpc.Error(ErrorCode.Rejected, "Selected agent does not support audio input"))
        .when(
          input.payload.isInstanceOf[MessagePayload.AudioAttachment] &&
            !binding.adapter.isInstanceOf[AudioAgent[?]]
        )
      _ <- checked(application.registerUser(author))
      result <- checked(application.invoke(input, binding, manual))
    } yield result

  /** Explicit read-only diagnostic; session lookup prevents unknown IDs from becoming a path lookup. */
  def providerRequest(sessionId: SessionId): IO[JsonRpc.Error, DiagnosticsRequest.Result] =
    for {
      _ <- checked(application.master.loadSession(sessionId))
      captures <- requestCaptures.get
      document <- ZIO.foreach(captures.get(sessionId))(readCapture)
    } yield DiagnosticsRequest.Result(document.flatten)

  /** Runs inside application-owned work, so capture association survives loss of the caller's connection/wait. Clear
    * before a new execution: a turn without a capture must never present a stale earlier request as its own.
    */
  private def captureRequest[E, A](sessionId: SessionId)(effect: IO[E, A]): IO[E, A] =
    ZIO.uninterruptibleMask { restore =>
      for {
        _ <- requestCaptures.update(_ - sessionId)
        captured <- LlmProviderPayloadDebug.withRequestCapture(restore(effect).exit)
        (outcome, path) = captured
        _ <- ZIO.foreachDiscard(path)(value =>
          requestCaptures.update { previous =>
            val updated = previous.updated(sessionId, value.toAbsolutePath.normalize)
            if updated.size > MaxCapturedSessions then updated.tail else updated
          }
        )
        value <- ZIO.suspendSucceed(outcome)
      } yield value
    }

  private def readCapture(path: Path): IO[JsonRpc.Error, Option[Json.Obj]] =
    ZIO
      .attemptBlocking[Either[JsonRpc.Error, Option[Json.Obj]]] {
        val stream = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        val bytes = try stream.readNBytes(DiagnosticsRequest.MaxCaptureBytes + 1)
        finally stream.close()
        if bytes.length > DiagnosticsRequest.MaxCaptureBytes then
          Left(JsonRpc.Error(ErrorCode.Rejected, "Provider request capture exceeds the diagnostic limit"))
        else {
          val text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString
          text
            .fromJson[Json.Obj]
            .left
            .map(_ => JsonRpc.Error(ErrorCode.Rejected, "Provider request capture is unavailable"))
            .flatMap { document =>
              if document.toJson.getBytes(UTF_8).length > DiagnosticsRequest.MaxCaptureBytes then
                Left(JsonRpc.Error(ErrorCode.Rejected, "Provider request capture exceeds the diagnostic limit"))
              else Right(Some(document))
            }
        }
      }
      .catchSome { case _: NoSuchFileException => ZIO.succeed(Right(None)) }
      .mapError(_ => JsonRpc.Error(ErrorCode.Rejected, "Provider request capture is unavailable"))
      .flatMap(ZIO.fromEither(_))

  private def owned[A](effect: IO[JsonRpc.Error, A])(
      onFailure: Cause[JsonRpc.Error] => IO[JsonRpc.Error, A] = cause =>
        ZIO.fail(cause.failureOption.getOrElse(JsonRpc.Error.InternalError))
  ): IO[JsonRpc.Error, A] =
    ZIO.uninterruptibleMask { restore =>
      for {
        terminal <- Promise.make[JsonRpc.Error, A]
        // Terminal mapping/delivery stays masked after interruptible work and its finalizers have stopped.
        fiber <- ZIO
          .uninterruptibleMask { _ =>
            LlmDebugCapture.withDirectory(debugDirectory)(effect).interruptible.exit.flatMap {
              case Exit.Success(value) => terminal.succeed(value).unit
              case Exit.Failure(cause) =>
                (ZIO
                  .logErrorCause("Configured operation failed unexpectedly", cause)
                  .when(cause.defects.nonEmpty) *>
                  ZIO
                    .logWarning("Configured operation interrupted before terminal delivery")
                    .when(cause.isInterrupted) *>
                  onFailure(cause)).exit.flatMap {
                  case Exit.Success(value) => terminal.succeed(value).unit
                  case Exit.Failure(error) =>
                    terminal.fail(error.failureOption.getOrElse(JsonRpc.Error.InternalError)).unit
                }
            }
          }
          .forkIn(scope)
        // A closed scope may interrupt forkIn before its body starts; no wait may be left hanging.
        _ <- fiber.poll.flatMap {
          case Some(exit) =>
            terminal.fail(JsonRpc.Error.InternalError).flatMap { delivered =>
              val log = exit match {
                case Exit.Failure(cause) =>
                  ZIO.logErrorCause("Configured operation stopped before terminal delivery", cause)
                case Exit.Success(_) => ZIO.logError("Configured operation stopped without a terminal result")
              }
              log.when(delivered).unit
            }
          case None => ZIO.unit
        }
        result <- restore(terminal.await)
      } yield result
    }

  private def checked[A](effect: IO[YallmoError, A]): IO[JsonRpc.Error, A] =
    effect.catchAll { error =>
      val response = checkedError(error)
      ZIO
        .logErrorCause("Configured domain operation failed", Cause.fail(error))
        .when(response == JsonRpc.Error.InternalError) *> ZIO.fail(response)
    }

  private def checkedError(error: YallmoError): JsonRpc.Error = error match {
    case YallmoError.StorageFailed(error)                            => checkedError(error)
    case _: YallmoError.SessionNotFound | _: YallmoError.BlobMissing =>
      JsonRpc.Error(ErrorCode.NotFound, "Not found")
    case _: YallmoError.SessionHeadConflict  => JsonRpc.Error(ErrorCode.Conflict, "Session head changed")
    case _: YallmoError.SessionAlreadyExists =>
      JsonRpc.Error(ErrorCode.Conflict, "Session already exists")
    case YallmoError.AgentExecutionFailed(_, _, cause: fmgp.yallmo.tts.TtsError) =>
      import fmgp.yallmo.tts.TtsError.*
      val reason = cause match {
        case Busy                                      => "Speech service busy"
        case TimedOut                                  => "Speech service timed out"
        case ModelNotInstalled                         => "Speech model not installed"
        case VoiceNotInstalled                         => "Speech voice not installed"
        case InvalidAudio | ResponseTooLarge           => "Invalid speech audio"
        case InvalidInput | NoSpeech | RequestTooLarge => "Invalid speech input"
        case _                                         => "Speech service unavailable"
      }
      JsonRpc.Error(if cause == Busy then ErrorCode.Busy else ErrorCode.Rejected, reason)
    case _: YallmoError.InvalidMessage =>
      JsonRpc.Error(ErrorCode.Rejected, "Invalid message for this invocation")
    case _: YallmoError.InvalidAgentDecision =>
      JsonRpc.Error(ErrorCode.Rejected, "Invocation requires a final answer; use turn.submit for agent actions")
    case YallmoError.BlobUploadFailed(reason) =>
      JsonRpc.Error(ErrorCode.Rejected, reason.message)
    case _: YallmoError.UnknownAgent | _: YallmoError.InvalidConfig =>
      JsonRpc.Error(ErrorCode.Rejected, "Invalid author or assistant configuration")
    case _ => JsonRpc.Error.InternalError
  }
}
