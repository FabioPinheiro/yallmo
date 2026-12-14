package fmgp.yallmo.server

import fmgp.yallmo.model.{AgentId, BlobId, MessageId}
import fmgp.yallmo.orchestration.{SessionId, SessionSummary}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import zio.*

/** Transport-neutral client. Optional mutations default to unavailable for existing read-only implementations. */
trait OrchestratorClient {
  def initialize(clientName: String = "yallmo-jvm"): IO[OrchestratorClient.Error, Initialize.Result]

  /** Cached negotiation only: never performs a second initialization/network request. */
  def capabilities: UIO[Option[Initialize.Result]] = ZIO.none
  @scala.annotation.nowarn("msg=unused explicit parameter")
  def submitTurn(
      target: TurnSubmit.Target,
      agentId: AgentId,
      task: fmgp.yallmo.orchestration.AgentTask,
      actingAgentId: AgentId,
      expectedHead: Option[fmgp.yallmo.model.MessageId] = None,
      resetContinuation: Boolean = false
  ): IO[OrchestratorClient.Error, TurnOutcome] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))

  def generateTurn(params: TurnGenerate.Params): IO[OrchestratorClient.Error, GenerationOutcome] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  def recoverTurn(id: String): IO[OrchestratorClient.Error, TurnRecover.Result] = {
    val _ = id
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Optional title-only mutation; None resets the title without changing the session ID. */
  def renameSession(params: SessionsRename.Params): IO[OrchestratorClient.Error, SessionState] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Optional revision-checked archive/unarchive; archived sessions remain readable and executable. */
  def setSessionArchived(params: SessionsArchive.Params): IO[OrchestratorClient.Error, SessionState] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Optional checked move to an existing message, without executing an agent or rewriting history. */
  def moveSessionHead(params: SessionsMoveHead.Params): IO[OrchestratorClient.Error, SessionState] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Creates a session pointer at an existing message, without inference or transcript changes. */
  def createSession(params: SessionsCreate.Params): IO[OrchestratorClient.Error, SessionState] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  def submitBranch(params: BranchesSubmit.Params): IO[OrchestratorClient.Error, BranchOutcome] = {
    val _ = params
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Optional operator diagnostic; reads a captured document, never a client-local/server-supplied file path. */
  @scala.annotation.nowarn("msg=unused explicit parameter")
  def providerRequest(sessionId: SessionId): IO[OrchestratorClient.Error, DiagnosticsRequest.Result] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))

  /** Optional trusted-operator provider administration; no client-local credentials or config files. */
  def listProviders: IO[OrchestratorClient.Error, ProvidersList.Result] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  @scala.annotation.nowarn("msg=unused explicit parameter")
  def startProviderLogin(params: ProvidersLoginStart.Params): IO[OrchestratorClient.Error, ProvidersLoginStart.Result] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  @scala.annotation.nowarn("msg=unused explicit parameter")
  def completeProviderLogin(
      params: ProvidersLoginComplete.Params
  ): IO[OrchestratorClient.Error, ProvidersLoginComplete.Result] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  @scala.annotation.nowarn("msg=unused explicit parameter")
  def cancelProviderLogin(params: ProvidersLoginCancel.Params): IO[OrchestratorClient.Error, Empty] =
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))

  def listSessions: IO[OrchestratorClient.Error, Chunk[SessionSummary]]
  def sessionState(id: SessionId): IO[OrchestratorClient.Error, SessionState] = {
    val _ = id
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }
  def loadSession(id: SessionId): IO[OrchestratorClient.Error, SessionSnapshot]

  /** Explicit immutable ancestry read. Stops before an already known head; does not execute or replay a turn. */
  def readHistory(
      head: MessageId,
      stopBefore: Option[MessageId] = None
  ): IO[OrchestratorClient.Error, Chunk[MessageSnapshot]] = {
    val _ = (head, stopBefore)
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }

  /** Explicit complete public body read, independent of session membership. */
  def readMessage(id: MessageId): IO[OrchestratorClient.Error, MessageSnapshot] = {
    val _ = id
    ZIO.fail(OrchestratorClient.Error.Remote(JsonRpc.Error.MethodNotFound))
  }
  def listMessages: IO[OrchestratorClient.Error, Chunk[MessageSnapshot]]
  def listAgentIds: IO[OrchestratorClient.Error, Chunk[AgentId]]
  def listBlobIds: IO[OrchestratorClient.Error, Chunk[BlobId]]
  def readBlob(
      id: BlobId,
      offset: Long = 0L,
      maxBytes: Int = MaxBlobChunkBytes
  ): IO[OrchestratorClient.Error, BlobsRead.Result]
  def close: UIO[Unit]
}

object OrchestratorClient {
  enum Error {
    case InvalidEndpoint
    case Transport(cause: Throwable)
    case Disconnected
    case RequestTimedOut
    case TooManyPendingRequests
    case InvalidResponse
    case Remote(error: JsonRpc.Error)
  }
}
