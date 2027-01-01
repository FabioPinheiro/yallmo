package fmgp.yallmo.server

import fmgp.yallmo.model.{
  AgentId,
  BlobId,
  BlobUploadFailure,
  BlobUploadLimits,
  Message,
  MessageId,
  MessagePayload,
  ToolExchanges,
  User,
  UserId,
  YallmoError
}
import fmgp.yallmo.orchestration.{
  BlobUploader,
  EventScope,
  EventSession,
  EventUpdate,
  OrchestrationEvents,
  SequencedEventUpdate,
  Session,
  SessionInfo,
  SessionSummary
}
import fmgp.yallmo.server.application.{ServerExecutionService, SkillInspection, LiveAudioService, SpeechSynthesis}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import java.util.{Base64, UUID}
import scala.collection.concurrent.TrieMap
import zio.*
import zio.json.*
import zio.json.ast.Json

/** Trusted-client read and submission handler. It owns neither transports nor an additional runtime/storage service.
  * Initialization state belongs to each connection; a future Unix adapter can use the same handler unchanged.
  */
private[server] final class OrchestratorRpc(
    configured: ServerExecutionService,
    restart: Option[ServerRestartControl] = None,
    users: Option[Map[UserId, User]] = None
) {
  import OrchestratorRpc.*

  private val webUsers = users.getOrElse(configured.application.webUsers)

  // Claimed initialize identities (including trusted in-process callers) never confer account authority.
  private def authenticatedAccount(connection: Connection): Option[User] = connection.principal.flatMap(webUsers.get)

  private def administrator(connection: Connection): Boolean = authenticatedAccount(connection).exists(_.admin)

  private def allowGitCommit(connection: Connection): Boolean =
    authenticatedAccount(connection).exists(_.enableGitCommit)

  private def restartAvailable(connection: Connection): Boolean = restart.nonEmpty && administrator(connection)

  private val master = configured.application.master
  private val skills = new SkillInspection(configured.application)

  private val instanceId = UUID.randomUUID().toString
  // Presence only: never inserted into the executable runtime registry or storage.
  private val humans = TrieMap.empty[UUID, UserId]
  // Process-lifetime ownership is independent of connection presence and never supplied by request authors.
  private val ownership = TrieMap.empty[UserId, Chunk[AgentId]]

  private def actors(user: UserId): Chunk[AgentId] =
    ownership.getOrElse(user, Chunk(UserId.chatAgent(user), UserId.websiteAgent(user)))

  /** Trusted in-process adapter only. Network transports must bind an authenticated principal. */
  def openConnection: UIO[Connection] = makeConnection(None)

  def openAuthenticatedConnection(user: UserId): UIO[Connection] = makeConnection(Some(user))

  private def makeConnection(principal: Option[UserId]): UIO[Connection] =
    (for {
      state <- Ref.Synchronized.make[ConnectionState](ConnectionState.Uninitialized)
      uploads <- Ref.make(Map.empty[BlobId, BlobUploader])
      pages <- EventPages.make
      active <- Ref.make(Map.empty[String, ActiveEvents])
      live <- configured.openLiveAudio
      scope = live.scope
      notifications <- Queue.bounded[Either[String, String]](64)
      _ <- scope.addFinalizerExit(_ => notifications.shutdown *> pages.close)
      _ <- (ZIO.sleep(1.minute) *> pages.expire).forever.interruptible.forkIn(scope)
      connection = new Connection(
        UUID.randomUUID(),
        principal,
        state,
        uploads,
        active,
        pages,
        live,
        scope,
        notifications
      )
      _ <- live.take
        .flatMap(event => notifications.offer(Right(JsonRpc.Notification(AudioUpdated.method, event).toJson)))
        .forever
        .catchAll(reason => notifications.offer(Left(reason)))
        .interruptible
        .forkIn(scope)
    } yield connection).uninterruptible

  def disconnect(connection: Connection): UIO[Unit] =
    connection.state.modifyZIO { _ =>
      ZIO
        .succeed(humans.remove(connection.id))
        .flatMap { removed =>
          ZIO.foreachDiscard(removed)(id => ZIO.logInfo(s"Viewer identity removed userId=${escapedHumanId(id)}"))
        }
        .as(((), ConnectionState.Closed))
        .tap(_ =>
          connection.uploads
            .getAndSet(Map.empty)
            .flatMap(uploads => ZIO.foreachDiscard(uploads.values)(_.abort.ignore)) *>
            connection.live.close *> connection.scope.close(Exit.unit) *> connection.notifications.shutdown *>
            configured.providers.disconnect(connection.id) *>
            stopEvents(connection, None)
        )
    }.uninterruptible
  private val methods = List(
    Initialize.method,
    SessionsList.method,
    SessionsPage.method,
    SessionsGet.method,
    SessionsState.method,
    MessagesRead.method,
    EventsRead.method,
    MessagesList.method,
    MessagesPage.method,
    MessagesAncestors.method,
    AgentsList.method,
    ToolsList.method,
    SkillsList.method,
    SkillsRead.method,
    AgentsSkills.method,
    AgentsInstructions.method,
    SkillsAvailability.method,
    BlobsList.method,
    BlobsRead.method,
    EventsSubscribe.method,
    SessionsActivity.method,
    EventsSubscriptions.method,
    EventsUnsubscribe.method
  )

  def handle(input: String, connection: Connection): UIO[Option[String]] =
    RpcWire.parse(input) match {
      case Left(_) => ZIO.some(JsonRpc.Failure(Json.Null, JsonRpc.Error.ParseError).toJson)
      case Right(Json.Arr(values)) if values.isEmpty || values.size > 64 =>
        ZIO.some(JsonRpc.Failure(Json.Null, JsonRpc.Error.InvalidRequest).toJson)
      case Right(Json.Arr(values)) =>
        // Only enforce equal shares if the actual replies (including commas and brackets) overflow.
        // Bound retained audio as we go, without replaying any batch member.
        ZIO
          .foldLeft(values)(Vector.empty[Reply]) { (replies, value) =>
            handleOne(value, connection).map {
              case None        => replies
              case Some(reply) =>
                val batch = replies :+ reply
                val available = RpcWire.MaxMessageBytes - batch.size - 1
                if batch.iterator.map(_.size).sum <= available then batch
                else batch.map(_.bounded(available / batch.size))
            }
          }
          .map(replies => Option.when(replies.nonEmpty)(replies.iterator.map(_.text).mkString("[", ",", "]")))
      case Right(value) => handleOne(value, connection).map(_.map(_.bounded(RpcWire.MaxMessageBytes).text))
    }

  private final case class Reply(text: String, id: Json, speech: Boolean = false) {
    val size = RpcWire.size(text)
    def bounded(limit: Int): Reply =
      if size <= limit then this
      else {
        val error = if speech then SpeechSynthesis.tooLarge
        else JsonRpc.Error(ErrorCode.Rejected, "RPC response exceeds wire limit")
        Reply(JsonRpc.Failure(id, error).toJson, id)
      }
  }

  private def handleOne(value: Json, connection: Connection): UIO[Option[Reply]] = value match {
    case Json.Obj(entries) =>
      val fields = entries.toMap
      val id = fields.get("id")
      val validId = id.forall {
        case Json.Str(value) => value.length <= 128
        case Json.Num(value) => value.toString.length <= 128
        case Json.Null       => true
        case _               => false
      }
      val method = fields.get("method").collect { case Json.Str(value) => value }
      if entries.size != fields.size || !fields.get("jsonrpc").contains(Json.Str(JsonRpc.Version)) ||
        !validId || method.isEmpty || fields.contains("result") || fields.contains("error")
      then invalidRequest
      else {
        val result = fields.getOrElse("params", Json.Obj()) match {
          case params: Json.Obj => invoke(method.getOrElse(""), params, connection, id.getOrElse(Json.Null))
          case _                => ZIO.fail(JsonRpc.Error.InvalidParams)
        }
        ZIO.logAnnotate("rpcMethod", method.getOrElse("").take(80)) {
          result.either
            .catchAllCause { cause =>
              if cause.isInterrupted then ZIO.refailCause(cause)
              else if method.contains(SpeechSynthesize.method) then
                ZIO.logError("Speech RPC failed").as(Left(JsonRpc.Error.InternalError))
              else ZIO.logErrorCause("RPC failed", cause).as(Left(JsonRpc.Error.InternalError))
            }
            .map { outcome =>
              id.map { turnId =>
                val response = outcome match {
                  case Right(result) => JsonRpc.Success(turnId, result).toJson
                  case Left(error)   => JsonRpc.Failure(turnId, error).toJson
                }
                Reply(response, turnId, method.contains(SpeechSynthesize.method))
              }
            }
        }
      }
    case _ => invalidRequest
  }

  private def invalidRequest: UIO[Option[Reply]] =
    ZIO.some(Reply(JsonRpc.Failure(Json.Null, JsonRpc.Error.InvalidRequest).toJson, Json.Null))

  private def invoke(
      method: String,
      params: Json.Obj,
      connection: Connection,
      responseId: Json
  ): IO[JsonRpc.Error, Json] =
    if method == Initialize.method then
      decode[Initialize.Params](params).flatMap { request =>
        val userId = connection.principal.orElse(request.userId)
        connection.state.modifyZIO { current =>
          for {
            _ <- ZIO
              .fail(JsonRpc.Error(ErrorCode.Forbidden, "Identity does not match authenticated user"))
              .when(connection.principal.nonEmpty && request.userId.exists(id => !connection.principal.contains(id)))
            _ <- current match {
              case ConnectionState.Closed => ZIO.fail(JsonRpc.Error(ErrorCode.Unauthorized, "Connection closed"))
              case ConnectionState.Initialized(id) if id != userId =>
                ZIO.fail(JsonRpc.Error(ErrorCode.Conflict, "Initialized identity cannot change"))
              case _ => ZIO.unit
            }
            registered <- domain(master.listAgentIds)
            owned = userId.fold(Chunk.empty[AgentId])(actors)
            _ <- ZIO.foreachDiscard(owned.filter(registered.contains)) { id =>
              for {
                known <- configured.application.isUser(id)
                _ <- ZIO
                  .fail(JsonRpc.Error(ErrorCode.Conflict, "Owned actor conflicts with a runtime agent"))
                  .unless(known)
              } yield ()
            }
            summaries <- configured.application.agentSummaries
            audio <- domain(configured.application.streamingTranscribers)
            user = userId.flatMap(configured.application.webUsers.get)
            speech = configured.application.speech
            result <- encode(
              Initialize.Result(
                instanceId,
                Identity(
                  userId.getOrElse(UserId("local-viewer")),
                  if userId.nonEmpty then Role.Operator else Role.Viewer,
                  owned,
                  admin = administrator(connection)
                ),
                if userId.nonEmpty then
                  methods ++ List(
                    TurnSubmit.method,
                    TurnGenerate.method,
                    TurnRecover.method,
                    SessionsRename.method,
                    SessionsArchive.method,
                    SessionsMoveHead.method,
                    SessionsCreate.method,
                    BranchesSubmit.method,
                    DiagnosticsRequest.method,
                    BlobsUpload.method,
                    AgentsInvoke.method,
                    SpeechSynthesize.method,
                    ScalamodeCapabilities.method,
                    ProvidersList.method,
                    ProvidersLoginStart.method,
                    ProvidersLoginComplete.method,
                    ProvidersLoginCancel.method
                  ) ++ Option.when(restartAvailable(connection))(ServerRestart.method).toList ++
                    (if audio.nonEmpty then
                       List(AudioStart.method, AudioAppend.method, AudioFinish.method, AudioCancel.method)
                     else Nil)
                else methods,
                List(EventsUpdate.method) ++ (if audio.nonEmpty && userId.nonEmpty then List(AudioUpdated.method)
                                              else Nil),
                MaxBlobChunkBytes,
                Some(Chunk.fromIterable(summaries.map(_.id))),
                audio,
                user
                  .flatMap(_.defaultAgentId)
                  .filter(id => summaries.exists(_.id == id) && !audio.exists(_.agentId == id)),
                speech = speech.voices.filter(_ => userId.nonEmpty),
                defaultTTS = user.flatMap(_.defaultTTS).flatMap(speech.defaultFor)
              )
            )
            _ <- ZIO.when(current == ConnectionState.Uninitialized) {
              ZIO.foreachDiscard(userId) { id =>
                ZIO.succeed {
                  ownership.getOrElseUpdate(id, owned)
                  humans.put(connection.id, id)
                } *>
                  ZIO.logInfo(s"Viewer identity registered userId=${escapedHumanId(id)}")
              }
            }
          } yield (result, ConnectionState.Initialized(userId))
        }.uninterruptible
      }
    else
      for {
        state <- connection.state.get
        _ <- ZIO
          .fail(JsonRpc.Error(ErrorCode.Unauthorized, "Initialize required"))
          .unless(state.isInstanceOf[ConnectionState.Initialized])
        result <- method match {
          case AudioStart.method =>
            operator(state) *> decode[AudioStart.Params](params)
              .flatMap(request => audioDomain(connection.live.start(request)))
              .flatMap(encode(_))
          case AudioAppend.method =>
            operator(state) *> decode[AudioAppend.Params](params)
              .flatMap(request => audioDomain(connection.live.append(request)))
              .flatMap(encode(_))
          case AudioFinish.method =>
            operator(state) *> decode[AudioFinish.Params](params).flatMap(request =>
              audioDomain(connection.live.finish(request))
            ) *> encode(Empty())
          case AudioCancel.method =>
            operator(state) *> decode[AudioCancel.Params](params).flatMap(request =>
              audioDomain(connection.live.cancel(request.recordingId))
            ) *> encode(Empty())
          case MessagesRead.method =>
            decode[MessagesRead.Params](params).flatMap(readMessage).flatMap(encode(_))
          case EventsRead.method =>
            decode[EventsRead.Params](params).flatMap(connection.pages.read).flatMap(encode(_))
          case SessionsActivity.method =>
            decode[SessionsActivity.Params](params).flatMap { request =>
              ZIO.fail(JsonRpc.Error.InvalidParams).unless(supportsActivity(request.scope.domain)) *>
                master.events
                  .activitySnapshot(request.scope.domain)
                  .flatMap(activity => encode(SessionsActivity.Result(master.events.streamId, activity)))
            }
          case EventsSubscribe.method =>
            decode[EventsSubscribe.Params](params).flatMap(subscribeEvents(_, connection))
          case EventsSubscriptions.method =>
            decode[EventsSubscriptions.Params](params) *> connection.active.get.flatMap { active =>
              encode(Chunk.fromIterable(active.values.toList.sortBy(_.subscription.id).map { entry =>
                EventsSubscriptions.Subscription(
                  entry.subscription.id,
                  master.events.streamId,
                  entry.nonce,
                  entry.scope,
                  entry.subscription.startSequence
                )
              }))
            }
          case EventsUnsubscribe.method =>
            decode[EventsUnsubscribe.Params](params).flatMap(request =>
              stopEvents(connection, Some(request.subscriptionId)) *> encode(Empty())
            )
          case SessionsList.method =>
            decode[Empty](params) *> domain(master.listSessions).flatMap(values => encode(values.sortBy(_.id.value)))
          case SessionsPage.method =>
            decode[SessionsPage.Params](params).flatMap(sessionPage(_, responseId))
          case SessionsState.method =>
            decode[SessionsState.Params](params)
              .flatMap(request => domain(master.loadSession(request.sessionId)))
              .flatMap(configured.sessionState)
              .flatMap(encode(_))
          case SessionsGet.method =>
            for {
              request <- decode[SessionsGet.Params](params)
              session <- ZIO.logAnnotate("sessionId", request.sessionId.value)(
                domain(master.loadSession(request.sessionId))
              )
              snapshot <- configured.sessionSnapshot(session)
              selected =
                if RpcWire.size(JsonRpc.Success(Json.Str(""), snapshot).toJson) > RpcWire.MaxMessageBytes then
                  snapshot.copy(messages = Seq.empty, historyHead = session.messages.lastOption.map(_.id))
                else snapshot
              result <- encode(selected)
            } yield result
          case SessionsRename.method =>
            for {
              _ <- operator(state)
              _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(params.fields.exists(_._1 == "title"))
              request <- decode[SessionsRename.Params](params)
              title = request.title.map(_.trim)
              _ <- ZIO
                .fail(JsonRpc.Error.InvalidParams)
                .when(
                  request.expectedRevision < 0 || title.exists(value =>
                    value.isEmpty || value.length > SessionsRename.MaxTitleLength ||
                      value.exists(char => Character.isISOControl(char) || char == '\u2028' || char == '\u2029')
                  )
                )
              session <- domain(master.loadSession(request.sessionId))
              info = session.info.getOrElse(SessionInfo()).copy(title = title)
              updated <- domain(master.updateSessionInfo(request.sessionId, request.expectedRevision, Some(info)))
              result <- configured.sessionState(updated).flatMap(encode(_))
            } yield result
          case SessionsArchive.method =>
            for {
              _ <- operator(state)
              request <- decode[SessionsArchive.Params](params)
              _ <- ZIO.fail(JsonRpc.Error.InvalidParams).when(request.expectedRevision < 0)
              updated <- domain(
                master.setSessionArchived(request.sessionId, request.expectedRevision, request.archived)
              )
              result <- configured.sessionState(updated).flatMap(encode(_))
            } yield result
          case SessionsCreate.method =>
            for {
              owner <- operator(state)
              request <- decode[SessionsCreate.Params](params)
              _ <- ZIO
                .fail(JsonRpc.Error.InvalidParams)
                .when(request.title.exists(value => !SessionsCreate.validTitle(value)))
              title = request.title.map(_.trim).getOrElse(SessionsCreate.defaultTitle(request.head))
              found <- domain(master.getMessage(request.head))
              _ <- ZIO.fromOption(found).orElseFail(JsonRpc.Error(ErrorCode.NotFound, "Message not found"))
              author = UserId.websiteAgent(owner)
              _ <- domain(configured.application.registerUser(author))
              _ <- domain(
                master.createSession(
                  request.name,
                  Chunk(author),
                  Some(SessionInfo(title = Some(title)))
                )
              )
              session <- domain(master.moveSessionHead(request.name, None, request.head))
              result <- configured.sessionState(session).flatMap(encode(_))
            } yield result
          case SessionsMoveHead.method =>
            for {
              _ <- operator(state)
              _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(params.fields.exists(_._1 == "expectedHead"))
              request <- decode[SessionsMoveHead.Params](params)
              session <- configured.moveSessionHead(request)
              result <- configured.sessionState(session).flatMap(encode(_))
            } yield result
          case MessagesAncestors.method =>
            decode[MessagesAncestors.Params](params).flatMap(messageAncestors).flatMap(encode(_))
          case MessagesList.method =>
            decode[Empty](params) *> domain(master.listMessages).flatMap(values =>
              encode(values.map(MessageSnapshot.from))
            )
          case MessagesPage.method =>
            decode[MessagesPage.Params](params).flatMap(messagePage(_, responseId)).flatMap(encode(_))
          case AgentsList.method =>
            decode[Empty](params) *> domain(master.listAgentIds).flatMap { values =>
              encode((values ++ Chunk.fromIterable(humans.values).flatMap(actors)).distinct.sortBy(AgentId.value))
            }
          case ToolsList.method =>
            for {
              request <- decode[ToolsList.Params](params)
              selection <- configured.resolveForCaller(request.agentId, allowGitCommit(connection)).mapError {
                case _: YallmoError.UnknownAgent =>
                  JsonRpc.Error(ErrorCode.NotFound, "No configured tool context for this agent")
                case _ => JsonRpc.Error(ErrorCode.Rejected, "Agent tool context unavailable")
              }
              result <- encode(ToolsList.from(selection.context.tools))
            } yield result
          case SkillsList.method =>
            decode[Empty](params) *> encode(skills.list)
          case SkillsRead.method =>
            decode[SkillsRead.Params](params).flatMap(skills.read).flatMap(encode(_))
          case AgentsSkills.method =>
            decode[AgentsSkills.Params](params)
              .flatMap(request => skills.agentsSkills(request.agentId))
              .flatMap(encode(_))
          case AgentsInstructions.method =>
            decode[AgentsInstructions.Params](params)
              .flatMap(request =>
                configured.inspectInstructions(request.agentId, allowGitCommit(connection)).mapError {
                  case _: YallmoError.UnknownAgent =>
                    JsonRpc.Error(ErrorCode.NotFound, "No configured instruction context for this agent")
                  case _ => JsonRpc.Error(ErrorCode.Rejected, "Agent instruction context unavailable")
                }
              )
              .flatMap(encode(_))
          case SkillsAvailability.method =>
            decode[SkillsAvailability.Params](params)
              .flatMap(request => skills.availability(request.name))
              .flatMap(encode(_))
          case BlobsList.method =>
            decode[Empty](params) *> domain(master.listBlobIds).flatMap(values => encode(values.sortBy(_.value)))
          case BlobsUpload.method =>
            // Serialize admission with disconnect, not with long-running turns or blob waiters.
            connection.state.modifyZIO { current =>
              (operator(current) *> upload(params, connection)).map(result => (result, current))
            }.uninterruptible
          case SpeechSynthesize.method =>
            operator(state) *> decode[SpeechSynthesize.Params](params)
              .flatMap(configured.application.speech.apply)
              .flatMap(encode(_))
          case BlobsRead.method  => readBlob(params)
          case TurnSubmit.method =>
            connection.pages.terminal {
              for {
                request <- decode[TurnSubmit.Params](params)
                author <- acting(state, request.actingAgentId)
                owner <- operator(state)
                outcome <- ZIO.logAnnotate(
                  "sessionId",
                  request.target match {
                    case TurnSubmit.Target.Existing(id) => id.value
                    case TurnSubmit.Target.New(name)    => name.fold("new")(_.value)
                  }
                ) {
                  ZIO.logAnnotate("agentId", AgentId.value(request.agentId)) {
                    configured.submit(
                      author,
                      request.target,
                      request.agentId,
                      request.task.prompt,
                      request.expectedHead,
                      request.resetContinuation,
                      request.recoveryId.map(owner -> _),
                      request.clientCapabilities,
                      allowGitCommit = allowGitCommit(connection)
                    )
                  }
                }
                result <- encode(outcome)
              } yield result
            }
          case TurnGenerate.method =>
            connection.pages.terminal {
              for {
                request <- decode[TurnGenerate.Params](params)
                _ <- acting(state, request.actingAgentId)
                owner <- operator(state)
                outcome <- ZIO.logAnnotate("sessionId", request.source.value) {
                  ZIO.logAnnotate("agentId", AgentId.value(request.agentId)) {
                    configured.generate(
                      request.source,
                      request.mode,
                      request.expectedHead,
                      request.agentId,
                      request.recoveryId.map(owner -> _),
                      allowGitCommit = allowGitCommit(connection)
                    )
                  }
                }
                result <- encode(outcome)
              } yield result
            }
          case TurnRecover.method =>
            for {
              request <- decode[TurnRecover.Params](params)
              owner <- operator(state)
              status <- configured.recoverTurn(owner, request.recoveryId)
              result <- encode(status)
            } yield result
          case BranchesSubmit.method =>
            connection.pages.terminal {
              for {
                request <- decode[BranchesSubmit.Params](params)
                author <- acting(state, request.actingAgentId)
                _ <- ZIO.fail(JsonRpc.Error.InvalidParams).when(request.task.prompt.trim.isEmpty)
                outcome <- configured.submitBranch(
                  author,
                  request.parentId,
                  request.agentId,
                  request.task.prompt,
                  allowGitCommit = allowGitCommit(connection)
                )
                result <- encode(outcome)
              } yield result
            }
          case ServerRestart.method =>
            for {
              control <- ZIO.fromOption(restart).orElseFail(JsonRpc.Error.MethodNotFound)
              user <- operator(state)
              _ <- ZIO
                .fail(JsonRpc.Error(ErrorCode.Forbidden, "Authenticated administrator required"))
                .unless(administrator(connection))
              _ <- decode[ServerRestart.Params](params)
              _ <- ZIO.logWarning(s"Dev rebuild/restart requested by userId=${escapedHumanId(user)}")
              _ <- control.request.mapError(_ =>
                JsonRpc.Error.InternalError.copy(
                  message = "Restart submission could not be confirmed; inspect journalctl --user -u yallmo-dev.service"
                )
              )
              result <- encode(ServerRestart.Result(accepted = true))
            } yield result
          case ScalamodeCapabilities.method =>
            operator(state) *> decode[Empty](params) *> encode(configured.application.manualJs.capabilities)
          case AgentsInvoke.method =>
            for {
              request <- decode[AgentsInvoke.Params](params)
              author <- acting(state, request.actingAgentId)
              response <- configured.invoke(
                author,
                request.agentId,
                request.input,
                request.scalamodeExecution,
                allowGitCommit = allowGitCommit(connection)
              )
              result <- encode(response)
            } yield result
          case ProvidersList.method =>
            operator(state) *> decode[Empty](params) *> configured.providers.list.flatMap(encode(_))
          case ProvidersLoginStart.method =>
            // Start admission shares the connection lock with disconnect, so no pending secret can outlive closure.
            connection.state.modifyZIO { current =>
              (for {
                _ <- operator(current)
                request <- decode[ProvidersLoginStart.Params](params)
                _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(request.providerId.length <= 1024)
                started <- configured.providers.start(connection.id, request.providerId)
                result <- encode(started)
              } yield (result, current))
            }
          case ProvidersLoginComplete.method =>
            for {
              _ <- operator(state)
              request <- decode[ProvidersLoginComplete.Params](params)
              completed <- configured.providers.complete(connection.id, request)
              result <- encode(completed)
            } yield result
          case ProvidersLoginCancel.method =>
            for {
              _ <- operator(state)
              request <- decode[ProvidersLoginCancel.Params](params)
              _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(request.attemptId.length <= 64)
              cancelled <- configured.providers.cancel(connection.id, request.attemptId)
              result <- encode(cancelled)
            } yield result
          case DiagnosticsRequest.method =>
            for {
              _ <- operator(state)
              request <- decode[DiagnosticsRequest.Params](params)
              result <- configured.providerRequest(request.sessionId).flatMap(encode(_))
            } yield result
          case _ => ZIO.fail(JsonRpc.Error.MethodNotFound)
        }
      } yield result

  private def supportsActivity(scope: EventScope): Boolean = scope match {
    case EventScope.Messages | EventScope.Graph => false
    case _                                      => true
  }

  private def subscribeEvents(request: EventsSubscribe.Params, connection: Connection): IO[JsonRpc.Error, Json] =
    ZIO.uninterruptibleMask { restore =>
      for {
        _ <- ZIO
          .fail(JsonRpc.Error.InvalidParams)
          .unless(
            request.nonce.nonEmpty && request.nonce.length <= 128 && request.nonce.forall(c => c >= '!' && c <= '~')
          )
        _ <- ZIO
          .fail(JsonRpc.Error.InvalidParams)
          .when(!supportsActivity(request.scope.domain) && request.activity.contains(true))
        subscription <- connection.state.modifyZIO { current =>
          for {
            _ <- ZIO
              .fail(JsonRpc.Error(ErrorCode.Unauthorized, "Connection closed"))
              .unless(current.isInstanceOf[ConnectionState.Initialized])
            subscription <- master.events
              .subscribe(request.scope.domain, includeActivity = request.activity.contains(true))
              .mapError(_ => JsonRpc.Error(ErrorCode.Busy, "Event capacity exceeded; retry subscription"))
            registration <- connection.active.modify { active =>
              if active.size >= OrchestratorRpc.MaxConnectionSubscriptions || active.values.exists(
                  _.nonce == request.nonce
                )
              then ((false, active.size), active)
              else
                (
                  (true, active.size + 1),
                  active.updated(subscription.id, ActiveEvents(subscription, request.nonce, request.scope))
                )
            }
            (registered, activeCount) = registration
            _ <- (subscription.close *> ZIO.fail(JsonRpc.Error(ErrorCode.Busy, "Too many event subscriptions")))
              .unless(registered)
            _ <- connection.pages.register(subscription.id)
            _ <- ZIO.logAnnotate("connectionId", connection.id.toString) {
              ZIO.logDebug(
                s"Event subscription registered subscriptionId=${subscription.id} nonce=${request.nonce.toJson} scope=${request.scope.toJson} activeSubscriptions=$activeCount"
              )
            }
            _ <- (subscription.take
              .flatMap { event =>
                eventNotification(ActiveEvents(subscription, request.nonce, request.scope), event, connection)
                  .flatMap(text => connection.notifications.offer(Right(text)))
              })
              .mapError {
                case error: JsonRpc.Error => error.message
                case reason               => reason.toString
              }
              .forever
              .catchAll {
                case "Subscription closed" => ZIO.unit
                case reason                => connection.notifications.offer(Left(reason)).unit
              }
              .interruptible
              .forkIn(connection.scope)
          } yield (subscription, current)
        }
        result <- restore {
          for {
            snapshot <- domain(request.scope match {
              case SubscriptionScope.Messages() | SubscriptionScope.Graph() =>
                ZIO.succeed(((Chunk.empty[Message], Chunk.empty[EventSession]), subscription.startSequence))
              case _: SubscriptionScope.All =>
                master.events.snapshot {
                  for {
                    messages <- master.listMessages
                    summaries <- master.listSessions
                    sessions <- ZIO.foreach(summaries)(summary =>
                      master.loadSession(summary.id).either.map(outcome => eventSessionSnapshot(summary, outcome, 0L))
                    )
                  } yield (messages, sessions)
                }
              case _: SubscriptionScope.Sessions =>
                master.events.snapshot {
                  master.listSessions.map(summaries =>
                    (
                      Chunk.empty[Message],
                      summaries.map(s =>
                        EventSession(s.id, s.agentIds, s.messageCount, None, 0L, meta = s.meta, info = s.info)
                      )
                    )
                  )
                }
              case SubscriptionScope.Session(id) =>
                master.events.snapshot {
                  master
                    .loadSession(id)
                    .map(session => (Chunk.fromIterable(session.messages), Chunk(EventSession.from(session, 0L))))
                    .catchSome { case YallmoError.StorageFailed(_: YallmoError.SessionNotFound) =>
                      ZIO.succeed((Chunk.empty[Message], Chunk.empty[EventSession]))
                    }
                }
            })
            ((messages, sessions), revision) = snapshot
            _ <- subscription.check.mapError(_ =>
              JsonRpc.Error(ErrorCode.Busy, "Event subscription invalidated; resubscribe")
            )
            pending <- subscription.takePendingObservations
            activity <- master.events.activitySnapshot(request.scope.domain).when(request.activity.contains(true))
            baseline = EventsSubscribe.Result(
              subscription.id,
              master.events.streamId,
              request.nonce,
              subscription.startSequence,
              messages.map(MessageSnapshot.from),
              sessions.map(_.copy(revision = revision)),
              pending.map(p =>
                EventPending(p.change.operationId, p.change.messages.map(MessageSnapshot.from), p.origin)
              ),
              request.scope,
              activity = activity
            )
            selected <- connection.pages.baseline(baseline)
            result <- encode(selected)
          } yield result
        }.onExit {
          case Exit.Success(_) => ZIO.unit
          case _               => stopEvents(connection, Some(subscription.id))
        }
      } yield result
    }

  private def stopEvents(connection: Connection, id: Option[String]): UIO[Unit] =
    connection.active
      .modify { active =>
        val removed = id.fold(active)(value => active.filter(_._1 == value))
        ((removed.values.toList, active.size - removed.size), active -- removed.keySet)
      }
      .flatMap { (removed, activeCount) =>
        ZIO.foreachDiscard(removed) { active =>
          connection.pages.remove(active.subscription.id) *> active.subscription.close *> ZIO.logAnnotate(
            "connectionId",
            connection.id.toString
          ) {
            ZIO.logDebug(
              s"Event subscription stopped subscriptionId=${active.subscription.id} nonce=${active.nonce.toJson} activeSubscriptions=$activeCount"
            )
          }
        }
      }

  /** All subscription senders share the connection's bounded notification queue and serialized transport writer. */
  def nextNotification(connection: Connection): IO[String, String] = connection.notifications.take.absolve

  private def eventNotification(
      active: ActiveEvents,
      event: SequencedEventUpdate,
      connection: Connection
  ): IO[JsonRpc.Error, String] = {
    val change: EventChange = event.change match {
      case EventUpdate.Pending(id, messages)             => EventChange.Pending(id, messages.map(MessageSnapshot.from))
      case EventUpdate.Confirmed(id, messages, sessions) =>
        EventChange.Confirmed(id, messages.map(MessageSnapshot.from), sessions)
      case EventUpdate.Uncertain(id)                    => EventChange.Uncertain(id)
      case EventUpdate.Activity(ids, running, revision) => EventChange.Activity(ids, running, revision)
    }
    def notification(selected: EventChange): String = JsonRpc
      .Notification(
        EventsUpdate.method,
        EventsUpdate
          .Params(active.subscription.id, master.events.streamId, active.nonce, event.sequence, selected, event.origin)
      )
      .toJson
    val text = notification(change)
    if RpcWire.size(text) <= 256 * 1024 then ZIO.succeed(text)
    else
      connection.pages
        .reference(active.subscription.id, change.toJson)
        .map(token => notification(EventChange.Referenced(token)))
  }

  private def readMessage(request: MessagesRead.Params): IO[JsonRpc.Error, MessagesRead.Result] =
    for {
      _ <- ZIO.fail(JsonRpc.Error.InvalidParams).when(request.offset < 0)
      found <- domain(master.getMessage(request.id))
      message <- ZIO.fromOption(found).orElseFail(JsonRpc.Error(ErrorCode.NotFound, "Message not found"))
      text = message.payload.contentStr
      _ <- ZIO
        .fail(JsonRpc.Error.InvalidParams)
        .unless(
          request.offset <= text.length &&
            !(request.offset > 0 && request.offset < text.length &&
              Character.isHighSurrogate(text.charAt(request.offset - 1)) && Character
                .isLowSurrogate(text.charAt(request.offset)))
        )
      end = MessagesRead.end(text, request.offset)
      result = MessagesRead.Result(
        MessageSnapshot.from(message),
        request.offset,
        text.substring(request.offset, end),
        text.length,
        end == text.length
      )
      _ <- ZIO
        .fail(JsonRpc.Error(ErrorCode.Rejected, "Message metadata exceeds wire limit"))
        .when(
          RpcWire.size(JsonRpc.Success(Json.Str("\u0000" * 128), result).toJson) > RpcWire.MaxMessageBytes
        )
    } yield result

  private def sessionPage(request: SessionsPage.Params, responseId: Json): IO[JsonRpc.Error, Json] =
    for {
      _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(request.limit > 0 && request.limit <= SessionsPage.MaxSessions)
      candidates <- domain(master.pageSessionPointers(request.after, request.limit + 1))
      empty <- encode(SessionsPage.Result(Chunk.empty, None))
      result <- {
        def fit(sessions: Chunk[SessionsPage.Pointer], previous: Json): IO[JsonRpc.Error, Json] = {
          val index = sessions.size
          if index == request.limit || index == candidates.size then ZIO.succeed(previous)
          else {
            val entry = candidates(index)
            val items = sessions :+ SessionsPage.Pointer(entry.id, entry.head, entry.title, entry.archived)
            val next = Option.when(index + 1 < candidates.size)(entry.id)
            encode(SessionsPage.Result(items, next)).flatMap { page =>
              if RpcWire.size(JsonRpc.Success(responseId, page).toJson) <= SessionsPage.MaxBytes then fit(items, page)
              else if index > 0 then ZIO.succeed(previous)
              else ZIO.fail(JsonRpc.Error(ErrorCode.Rejected, "Session pointer exceeds page limit"))
            }
          }
        }
        fit(Chunk.empty, empty)
      }
    } yield result

  private def messagePage(request: MessagesPage.Params, responseId: Json): IO[JsonRpc.Error, MessagesPage.Result] =
    for {
      _ <- ZIO
        .fail(JsonRpc.Error.InvalidParams)
        .unless(
          request.limit > 0 && request.limit <= MessagesPage.MaxMessages &&
            !(request.head.nonEmpty && (request.before.nonEmpty || request.parent.nonEmpty))
        )
      before = request.before.map(cursor => (cursor.timestamp, cursor.id))
      candidates <- (request.head, request.parent) match {
        case (Some(head), _)   => messagePageAncestry(head, request.limit)
        case (_, Some(parent)) => domain(master.pageChildren(parent, before, request.limit + 1))
        case _                 => domain(master.pageMessages(before, request.limit + 1))
      }
      graph <- if request.graph then messagePageDetails(candidates, request.limit).asSome else ZIO.none
      result <- {
        val emptyGraph = graph.map(_ => Chunk.empty[MessagesPage.Detail])
        def fit(page: MessagesPage.Result, bytes: Long): IO[JsonRpc.Error, MessagesPage.Result] = {
          val index = page.messages.size
          if index == request.limit || index == candidates.size then ZIO.succeed(page)
          else {
            val header = MessageSnapshot.from(candidates(index))
            val next = Option.when(request.head.isEmpty && index + 1 < candidates.size)(
              MessagesPage.Cursor(header.timestamp, header.id)
            )
            val detail = graph.map(_(index))
            for {
              encodedHeader <- encode(header)
              detailBytes <- detail.fold[IO[JsonRpc.Error, Long]](ZIO.succeed(0L))(
                value => encode(value).map(json => RpcWire.size(json.toJson).toLong)
              )
              empty <- encode(MessagesPage.Result(Chunk.empty, next, emptyGraph))
              // Measure the envelope with empty arrays; entries add only their encoded sizes and one comma per array.
              commas = if index == 0 then 0 else if request.graph then 2 else 1
              arrayBytes = bytes + RpcWire.size(encodedHeader.toJson) + detailBytes + commas
              totalBytes = arrayBytes + RpcWire.size(JsonRpc.Success(responseId, empty).toJson)
              result <-
                if totalBytes <= MessagesPage.TargetMaxBytes then
                  fit(
                    MessagesPage.Result(
                      page.messages :+ header,
                      next,
                      page.graph.zip(detail).map((items, item) => items :+ item)
                    ),
                    arrayBytes
                  )
                else if index > 0 then ZIO.succeed(page)
                else ZIO.fail(JsonRpc.Error(ErrorCode.Rejected, "Message header exceeds page limit"))
            } yield result
          }
        }
        fit(MessagesPage.Result(Chunk.empty, None, emptyGraph), 0L)
      }
    } yield result

  private def messagePageAncestry(head: MessageId, limit: Int): IO[JsonRpc.Error, Chunk[Message]] = {
    def loop(next: Option[MessageId], messages: Chunk[Message], seen: Set[MessageId]): IO[JsonRpc.Error, Chunk[Message]] =
      next match {
        case Some(id) if messages.size < limit =>
          for {
            _ <- ZIO.fail(JsonRpc.Error.InternalError).when(seen.contains(id))
            found <- domain(master.getMessage(id))
            message <- ZIO.fromOption(found).orElseFail(JsonRpc.Error(ErrorCode.NotFound, "Message ancestry unavailable"))
            ancestry <- loop(message.parentId, messages :+ message, seen + id)
          } yield ancestry
        case _ => ZIO.succeed(messages)
      }
    loop(Some(head), Chunk.empty, Set.empty)
  }

  private def messagePageDetails(candidates: Chunk[Message], limit: Int): IO[JsonRpc.Error, Chunk[MessagesPage.Detail]] = {
    val messages = candidates.take(limit)
    val ids = messages.map(_.id)
    val byId = candidates.map(message => message.id -> message).toMap
    val maxPointers = 8
    for {
      counts <- domain(master.childCounts(ids))
      sessions <- domain(master.sessionHeads(ids, maxPointers + 1))
      details <- ZIO.foreach(messages.zipWithIndex) { (message, index) =>
        val pointers = sessions(index)
        val paired = (message.payload, message.parentId) match {
          case (_: MessagePayload.ToolOutput, Some(parentId)) =>
            val parent = byId.get(parentId).fold(domain(master.getMessage(parentId)))(parent => ZIO.some(parent))
            parent.map(_.exists(parent => ToolExchanges.validate(Seq(parent, message)).isRight))
          case _ => ZIO.succeed(false)
        }
        paired.map { pairedWithParent =>
          MessagesPage.Detail(
            message.id,
            counts(index),
            pointers.take(maxPointers).map { case (id, title) => MessagesPage.Pointer(id, title) },
            pointers.size > maxPointers,
            pairedWithParent
          )
        }
      }
    } yield details
  }

  private def messageAncestors(request: MessagesAncestors.Params): IO[JsonRpc.Error, MessagesAncestors.Result] =
    for {
      _ <- ZIO
        .fail(JsonRpc.Error.InvalidParams)
        .unless(
          request.maxMessages > 0 && request.maxMessages <= MessagesAncestors.MaxMessages &&
            request.maxBytes >= 1024 && request.maxBytes <= MessagesAncestors.MaxBytes
        )
      inventory <- domain(master.listMessages)
      result <- ZIO.fromEither {
        val objects = inventory.iterator.map(m => m.id -> m).toMap
        var next = Option(request.head).filterNot(request.stopBefore.contains)
        var messages = List.empty[MessageSnapshot]
        var bytes = 1024L // Envelope, IDs and paging metadata allowance.
        var seen = Set.empty[MessageId]
        var failure = Option.empty[JsonRpc.Error]
        var full = false
        while next.nonEmpty && messages.size < request.maxMessages && !full && failure.isEmpty do {
          val id = next.get
          objects.get(id) match {
            case None => failure = Some(JsonRpc.Error(ErrorCode.NotFound, "Message ancestry unavailable"))
            case Some(_) if seen.contains(id) => failure = Some(JsonRpc.Error.InternalError)
            case Some(message)                =>
              val snapshot = MessageSnapshot.from(message)
              val size = RpcWire.size(snapshot.toJson).toLong + 1L
              if bytes + size > request.maxBytes then {
                if messages.isEmpty then
                  failure = Some(JsonRpc.Error(ErrorCode.Rejected, "Message exceeds ancestry page limit"))
                full = true
              } else {
                messages = snapshot :: messages
                bytes += size
                seen += id
                next = message.parentId.filterNot(request.stopBefore.contains)
              }
          }
        }
        failure.toLeft(MessagesAncestors.Result(Chunk.fromIterable(messages), next))
      }
    } yield result

  private def operator(state: ConnectionState): IO[JsonRpc.Error, UserId] = state match {
    case ConnectionState.Initialized(Some(id)) => ZIO.succeed(id)
    case _ => ZIO.fail(JsonRpc.Error(ErrorCode.Forbidden, "Operator permission unavailable for this connection"))
  }

  private def acting(state: ConnectionState, id: AgentId): IO[JsonRpc.Error, AgentId] =
    for {
      user <- operator(state)
      _ <- ZIO
        .fail(JsonRpc.Error(ErrorCode.Forbidden, "Acting agent is not owned by the connected user"))
        .unless(ownership.get(user).exists(_.contains(id)))
    } yield id

  private def escapedHumanId(id: UserId): String =
    UserId.value(id).toJson.flatMap { char =>
      if Character.isISOControl(char) then f"\\u${char.toInt}%04x" else char.toString
    }

  private def readBlob(params: Json.Obj): IO[JsonRpc.Error, Json] =
    for {
      request <- decode[BlobsRead.Params](params)
      _ <- ZIO
        .fail(JsonRpc.Error.InvalidParams)
        .unless(
          request.offset >= 0 && request.maxBytes > 0 && request.maxBytes <= MaxBlobChunkBytes
        )
      blob <- domain(master.readBlob(request.blobId))
      _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(request.offset <= blob.bytes.size.toLong)
      end = (request.offset + request.maxBytes).min(blob.bytes.size.toLong).toInt
      bytes = blob.bytes.slice(request.offset.toInt, end)
      result <- encode(
        BlobsRead.Result(
          blob.id,
          request.offset,
          Base64.getEncoder.encodeToString(bytes.toArray),
          blob.bytes.size.toLong,
          end == blob.bytes.size
        )
      )
    } yield result

  private def upload(params: Json.Obj, connection: Connection): IO[JsonRpc.Error, Json] =
    for {
      command <- decode[BlobsUpload.Params](params)
      result <- command match {
        case BlobsUpload.Params.Begin(blobId, total) =>
          domain(for {
            uploader <- master.beginBlobUpload(blobId, total)
            _ <- connection.uploads.update(_.updated(blobId, uploader))
            // Drop retained capabilities after the observed outcome or bounded dependency wait, even without traffic.
            // Blocked uninterruptible publication can delay this lookup and expiry beyond MaximumLifetime.
            // Identity protects a replacement Begin.
            _ <- (master.readBlob(blobId, BlobUploadLimits.AwaitTimeout).ignore *>
              forgetUpload(connection, uploader)).interruptible.forkDaemon
          } yield BlobsUpload.Result.Begun(uploader.blobId))
        case BlobsUpload.Params.Append(id, offset, encoded) =>
          for {
            _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(encoded.length <= BlobsUpload.MaxEncodedChunkChars)
            bytes <- ZIO.attempt(Base64.getDecoder.decode(encoded)).mapError(_ => JsonRpc.Error.InvalidParams)
            _ <- ZIO
              .fail(JsonRpc.Error.InvalidParams)
              .unless(
                bytes.nonEmpty && bytes.length <= MaxBlobChunkBytes && Base64.getEncoder
                  .encodeToString(bytes) == encoded
              )
            uploader <- ownedUpload(connection, id)
            next <- domain(uploader.append(offset, Chunk.fromArray(bytes)))
          } yield BlobsUpload.Result.Appended(id, next)
        case BlobsUpload.Params.Complete(id) =>
          ownedUpload(connection, id)
            .flatMap { uploader =>
              domain(uploader.complete).tap(_ => forgetUpload(connection, uploader))
            }
            .map(BlobsUpload.Result.Completed(_))
        case BlobsUpload.Params.Abort(id) =>
          ownedUpload(connection, id)
            .flatMap { uploader =>
              domain(uploader.abort).tap(_ => forgetUpload(connection, uploader))
            }
            .as(BlobsUpload.Result.Aborted(id))
      }
      json <- encode[BlobsUpload.Result](result)
    } yield json

  private def forgetUpload(connection: Connection, uploader: BlobUploader): UIO[Unit] =
    connection.uploads.update { current =>
      if current.get(uploader.blobId).exists(_ eq uploader) then current - uploader.blobId else current
    }

  private def ownedUpload(connection: Connection, id: BlobId): IO[JsonRpc.Error, BlobUploader] =
    domain(
      connection.uploads.get.flatMap(current =>
        ZIO
          .fromOption(current.get(id))
          .orElseFail(YallmoError.BlobUploadFailed(BlobUploadFailure.Unknown))
      )
    )

  private def decode[A: JsonDecoder](params: Json): IO[JsonRpc.Error, A] =
    ZIO.fromEither(params.as[A]).mapError(_ => JsonRpc.Error.InvalidParams)

  private def encode[A: JsonEncoder](value: A): IO[JsonRpc.Error, Json] =
    ZIO
      .fromEither(value.toJsonAST)
      .tapError(details => ZIO.logError(s"RPC response encoding failed: $details"))
      .mapError(_ => JsonRpc.Error.InternalError)

  /** Expected live-audio errors have a fixed safe projection, independent of legacy storage/session mapping. */
  private[server] def audioDomain[A](effect: IO[YallmoError, A]): IO[JsonRpc.Error, A] =
    effect.mapError {
      case YallmoError.AudioStreamBusy => JsonRpc.Error(ErrorCode.Busy, "Live audio capacity is busy")
      case _: YallmoError.InvalidConfig | _: YallmoError.ProtocolFailure | _: YallmoError.UnknownAgent =>
        JsonRpc.Error(ErrorCode.Rejected, "Invalid live audio configuration, recording or sequence")
      case _: YallmoError.AudioStreamTimedOut   => JsonRpc.Error(ErrorCode.TimedOut, "Live audio timed out")
      case _: YallmoError.AuthenticationFailure =>
        JsonRpc.Error(ErrorCode.Rejected, "Audio engine authentication rejected")
      case _: YallmoError.AudioStreamFailed =>
        JsonRpc.Error(ErrorCode.Rejected, "Live audio operation rejected or failed")
      case _ => JsonRpc.Error.InternalError
    }

  private def domain[A](effect: IO[YallmoError, A]): IO[JsonRpc.Error, A] =
    effect.catchAll { error =>
      val response = storageError(error)
      ZIO
        .logErrorCause("RPC domain operation failed", Cause.fail(error))
        .when(response == JsonRpc.Error.InternalError) *> ZIO.fail(response)
    }

  private def storageError(error: YallmoError): JsonRpc.Error = error match {
    case YallmoError.StorageFailed(error)                            => storageError(error)
    case _: YallmoError.SessionNotFound | _: YallmoError.BlobMissing =>
      JsonRpc.Error(ErrorCode.NotFound, "Not found")
    case _: YallmoError.SessionAlreadyExists => JsonRpc.Error(ErrorCode.Conflict, "Session already exists")
    case _: YallmoError.SessionHeadConflict  =>
      JsonRpc.Error(ErrorCode.Conflict, "Session head changed. Reload the current head before updating again.")
    case _: YallmoError.InvalidMessage =>
      JsonRpc.Error(ErrorCode.Rejected, "Target message ancestry is unavailable or invalid")
    case _: YallmoError.SessionMetadataConflict =>
      JsonRpc.Error(ErrorCode.Conflict, "Conversation details changed. Reload the latest title before saving again.")
    case _: YallmoError.InvalidSessionInfo    => JsonRpc.Error(ErrorCode.Rejected, "Invalid conversation details")
    case _: YallmoError.BlobAlreadyExists     => JsonRpc.Error(ErrorCode.Conflict, "Blob already exists")
    case YallmoError.BlobUploadFailed(reason) =>
      reason match {
        case BlobUploadFailure.Capacity => JsonRpc.Error(ErrorCode.Busy, reason.message)
        case BlobUploadFailure.Unknown  => JsonRpc.Error(ErrorCode.NotFound, reason.message)
        case BlobUploadFailure.Storage  => JsonRpc.Error.InternalError
        case _                          => JsonRpc.Error(ErrorCode.Rejected, reason.message)
      }
    case _ => JsonRpc.Error.InternalError
  }
}

private[server] object OrchestratorRpc {
  private[server] def eventSessionSnapshot(
      summary: SessionSummary,
      outcome: Either[YallmoError, Session],
      revision: Long
  ): EventSession = outcome match {
    case Right(session) => EventSession.from(session, revision)
    case Left(_)        =>
      EventSession(
        summary.id,
        summary.agentIds,
        summary.messageCount,
        None,
        revision,
        Some("Session history unavailable"),
        meta = summary.meta,
        info = summary.info
      )
  }

  enum ConnectionState {
    case Uninitialized
    case Initialized(userId: Option[UserId])
    case Closed
  }

  private[server] val MaxConnectionSubscriptions = 8

  private final case class ActiveEvents(
      subscription: OrchestrationEvents.Subscription,
      nonce: String,
      scope: SubscriptionScope
  )

  final class Connection private[OrchestratorRpc] (
      val id: UUID,
      private[OrchestratorRpc] val principal: Option[UserId],
      private[OrchestratorRpc] val state: Ref.Synchronized[ConnectionState],
      private[server] val uploads: Ref[Map[BlobId, BlobUploader]],
      private[OrchestratorRpc] val active: Ref[Map[String, ActiveEvents]],
      private[OrchestratorRpc] val pages: EventPages,
      private[OrchestratorRpc] val live: LiveAudioService#Connection,
      private[OrchestratorRpc] val scope: Scope.Closeable,
      private[OrchestratorRpc] val notifications: Queue[Either[String, String]]
  ) {

    /** Correlate transport closure with payload-free subscription diagnostics, without exposing subscription state. */
    private[server] def eventSubscriptionId: UIO[Option[String]] =
      active.get.map(values => Option.when(values.nonEmpty)(values.keys.toList.sorted.mkString(",")))
  }
}
