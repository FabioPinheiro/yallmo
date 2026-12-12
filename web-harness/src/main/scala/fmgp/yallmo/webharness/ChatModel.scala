package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.{EventBus, Var}
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{AgentTask, EventSession, SessionId, SessionSummary}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

/** Retained composer and canonical transcript. Captured input is bookkeeping, never a transcript message. */
private[webharness] final case class ChatConversation(
    snapshot: Option[SessionSnapshot] = None,
    creating: Boolean = true,
    newSubmitted: Boolean = false,
    nameCollision: Boolean = false,
    terminalHead: Option[MessageId] = None,
    publicationPending: Boolean = false,
    name: Option[SessionId] = None,
    draft: String = "",
    draftVersion: Long = 0L,
    agent: Option[AgentId] = None,
    resetContinuation: Boolean = true,
    loading: Boolean = false,
    reloadRequired: Boolean = false,
    reviewRequired: Boolean = false,
    feedReady: Boolean = false,
    serverPending: List[MessageSnapshot] = Nil,
    notice: String = ""
)

/** One captured submission, independent of subsequent draft edits and route changes. */
private[webharness] final case class ChatPendingTurn(
    conversation: String,
    author: AgentId,
    prompt: String,
    recoveryId: Option[String] = None,
    serverInstance: String = "",
    recovering: Boolean = false
)

private[webharness] final case class ChatState(
    active: String = "",
    conversations: Map[String, ChatConversation] = Map("" -> ChatConversation()),
    sessions: List[SessionSummary] = Nil,
    agents: List[AgentId] = Nil,
    defaultAgentId: Option[AgentId] = None,
    enabled: Boolean = false,
    pending: Option[ChatPendingTurn] = None,
    voiceBusy: Boolean = false,
    branchBusy: Boolean = false,
    listError: String = ""
) {

  /** Selected conversation; relies on the invariant that `active` is present in `conversations`. */
  def current: ChatConversation = conversations(active)

  /** Human-readable active session name; an unsent conversation has no persisted session yet. */
  def conversationName: String =
    if active.isEmpty then "New conversation"
    else {
      val info = current.snapshot.flatMap(_.info).orElse(sessions.find(_.id.value == active).flatMap(_.info))
      SessionPresentation.displayName(active, info)
    }

  /** Submission controls for the selected conversation, not transcript presentation. */
  def currentPending: Option[ChatPendingTurn] = pending.filter(_.conversation == active)

  /** Whether a nonblank draft needs a valid configured agent, used for the inline Send warning. */
  def needsAgent: Boolean = current.draft.trim.nonEmpty && !current.agent.exists(agents.contains)

  /** First reason Send cannot proceed, shared by the button gate and rejected-keyboard-send notifications. */
  def sendBlockedReason: Option[String] =
    if !enabled then Some("Reconnect to a chat-enabled server before sending.")
    else if branchBusy then Some("Wait for the unnamed branch execution before sending.")
    else if voiceBusy then Some("Finish or discard dictation before sending.")
    else if pending.nonEmpty then Some("Wait for the pending turn to finish before sending.")
    else if current.nameCollision then
      Some("That conversation name already exists. Explicitly resume it or choose another name.")
    else if current.terminalHead.nonEmpty then Some("Wait for canonical history to reconcile the completed turn.")
    else if !current.feedReady then Some("Wait for the live session subscription before sending.")
    else if current.loading then Some("Wait for history to load before sending.")
    else if current.reviewRequired || current.reloadRequired || (!current.creating && current.snapshot.isEmpty) then
      Some("Reload history and review the transcript before sending again.")
    else if current.draft.trim.isEmpty then Some("Write a message before sending.")
    else if needsAgent then Some("Choose an agent before sending.")
    else None

  /** Sending is allowed only when connection, pending-work, history, draft and agent checks all pass. */
  def canSend: Boolean = sendBlockedReason.isEmpty
}

/** A terminal reply from a successful local submission, not a transcript or history-loading event. */
private[webharness] final case class CompletedChatReply(conversation: String, text: String)

/** App-owned drafts and terminal bookkeeping; the mounted Chat or graph session composer owns the scoped event feed. No
  * authoring replay.
  */
private[webharness] final class ChatModel(
    client: OrchestratorWSClient,
    notify: UiNotice => Unit = _ => (),
    schedule: (Int, () => Unit) => (() => Unit) = ConnectionRecovery.schedule
)(using ExecutionContext) {
  val state = Var(ChatState())
  val voiceInsertions = new EventBus[VoiceInsertion]
  val completedReplies = new EventBus[CompletedChatReply]

  /** Canonical session-feed snapshots, including their process-local publication revision. */
  val sessionSnapshots = new EventBus[(SessionSnapshot, Long)]
  private var initializedIdentity = Option.empty[AgentId]
  private var inventory = Option.empty[SessionInventoryFeed]
  private var summaryRevisions = Map.empty[SessionId, Long]
  private var liveSummaries = Map.empty[SessionId, SessionSummary]
  private var mounted = false
  private var visible = true
  private var connected = false
  private var inventoryEnabled = true
  private var feed = Option.empty[ChatSessionFeed]
  private var feedOwner = ""
  private var connectionInfo = Option.empty[Initialize.Result]
  private var recoveryVersion = 0L
  private var recoveryReading = false
  private var recoveryFailures = 0
  private var cancelRecovery = Option.empty[() => Unit]
  private var cancelPublication = Option.empty[() => Unit]
  private var publicationVersion = 0L

  private def stopPublicationRead(): Unit = {
    publicationVersion += 1
    cancelPublication.foreach(_())
    cancelPublication = None
  }

  private def stopRecoveryRead(): Unit = {
    recoveryVersion += 1
    recoveryReading = false
    cancelRecovery.foreach(_())
    cancelRecovery = None
  }

  private def retire(): Unit = {
    stopPublicationRead()
    val previous = feed
    feed = None
    previous.foreach(_.stop())
    state.update(s =>
      s.copy(conversations = s.conversations.map { case (key, c) =>
        key -> c.copy(
          feedReady = false,
          serverPending = Nil,
          loading = false,
          reloadRequired = c.reloadRequired || c.snapshot.nonEmpty
        )
      })
    )
  }

  def enter(visibleNow: Boolean = true, refreshSessions: Boolean = true): Unit = {
    mounted = true
    visible = visibleNow
    inventoryEnabled = refreshSessions
    if !refreshSessions then stopInventory()
    if connected then { refreshList(); attach() }
  }
  def leave(): Unit = { mounted = false; inventoryEnabled = false; stopInventory(); retire() }
  def visibilityChanged(value: Boolean): Unit = if visible != value then {
    visible = value
    if visible then { refreshList(); attach() }
    else { stopInventory(); retire() }
  }

  private def attach(reviewed: Boolean = false): Unit = if mounted && visible && connected && feed.isEmpty then {
    val s = state.now()
    val key = s.active
    val target = s.current.snapshot
      .map(_.id)
      .orElse(Option.when(key.nonEmpty)(SessionId.unsafe(key)))
      .orElse(s.current.name)
      .getOrElse(SessionId.unsafe(java.util.UUID.randomUUID().toString))
    edit(key)(_.copy(name = Some(target)))
    feedOwner = key
    val terminalAtSubscribe = s.current.terminalHead
    val next = new ChatSessionFeed(
      target,
      (scope, callback) => client.subscribeEvents(callback, scope),
      value => {
        edit(feedOwner) { c =>
          val collision = c.creating && !c.newSubmitted && value.snapshot.nonEmpty
          val converged = c.terminalHead.exists(head => value.snapshot.exists(_.messages.exists(_.id == head))) ||
            (value.baseline && !value.loading && value.error.isEmpty && value.snapshot.nonEmpty && terminalAtSubscribe == c.terminalHead)
          val reconciled = c.publicationPending && (c.terminalHead.isEmpty || converged) &&
            !value.loading && value.error.isEmpty && value.pending.isEmpty
          c.copy(
            snapshot = if collision then c.snapshot else value.snapshot.orElse(c.snapshot),
            creating = c.creating && !(c.newSubmitted && value.snapshot.nonEmpty),
            nameCollision = collision,
            terminalHead = if converged then None else c.terminalHead,
            publicationPending = c.publicationPending && !reconciled,
            serverPending = if collision then Nil else value.pending,
            loading = value.loading,
            feedReady = !value.loading && value.error.isEmpty,
            reloadRequired =
              if value.error.nonEmpty then true
              else if reconciled || (c.loading && !value.loading) then false
              else c.reloadRequired,
            reviewRequired =
              if reviewed && c.loading && !value.loading && value.error.isEmpty then false else c.reviewRequired,
            notice = if collision then
              "That conversation name already exists. Explicitly resume it or choose another name. Your New draft is retained."
            else value.error.getOrElse(c.notice)
          )
        }
        if !state.now().conversations(feedOwner).publicationPending then stopPublicationRead()
        value.snapshot.foreach { snapshot =>
          sessionSnapshots.emit((snapshot, value.revision))
          mergeSummaries(
            List(
              EventSession(
                snapshot.id,
                snapshot.agentIds,
                snapshot.messages.size.toLong,
                snapshot.messages.lastOption.map(_.id),
                value.revision,
                meta = snapshot.meta,
                info = snapshot.info
              )
            )
          )
        }
      }
    )
    feed = Some(next)
    next.start()
  }

  private def edit(id: String)(f: ChatConversation => ChatConversation): Unit =
    state.update(s => s.copy(conversations = s.conversations.updated(id, f(s.conversations(id)))))

  // Graph owns inventory while mounted, including when Live is paused. Its session composer may still own a scoped
  // Chat feed, but must not start a second inventory feed.
  def configure(info: Initialize.Result, refreshSessions: Boolean = true): Unit = {
    val wasConnected = connected
    stopRecoveryRead()
    stopInventory()
    summaryRevisions = Map.empty
    liveSummaries = Map.empty
    val firstConnection = connectionInfo.isEmpty
    connectionInfo = Some(info)
    connected = true
    if wasConnected then retire()
    inventoryEnabled = refreshSessions && mounted
    initializedIdentity = info.identity.chatAgent
    val agents = info.configuredAgentIds.toList
      .flatMap(_.toList)
      .filterNot(id => info.streamingTranscribers.exists(_.agentId == id))
    val defaultAgent = info.defaultAgentId.filter(agents.contains)
    state.update(s =>
      s.copy(
        enabled = OrchestratorWSClient.canChat(info) && initializedIdentity.nonEmpty,
        agents = agents,
        defaultAgentId = defaultAgent,
        // Reconnecting must preserve explicit selections, including a deliberately cleared selection.
        conversations = if firstConnection then
          s.conversations.map { case (key, c) => key -> c.copy(agent = c.agent.orElse(defaultAgent)) }
        else s.conversations
      )
    )
    if inventoryEnabled then refreshList()
    if !refreshSessions then retire()
    attach()
    recoverPending()
  }

  def disable(): Unit = {
    connected = false
    stopRecoveryRead()
    stopInventory()
    retire()
    state.update(_.copy(enabled = false))
  }

  def refresh(): Unit = {
    stopInventory()
    refreshList()
    reload()
  }

  /** Inventory-only update from the graph snapshot; never reload an active transcript or change its draft/continuation.
    */
  def updateSummaries(summaries: List[SessionSummary]): Unit = {
    liveSummaries = Map.empty
    summaryRevisions = Map.empty
    state.update(_.copy(sessions = SessionPresentation.sorted(summaries), listError = ""))
  }

  private def stopInventory(): Unit = {
    inventory.foreach(_.stop())
    inventory = None
  }

  private def mergeSummaries(updates: List[EventSession]): Unit = {
    updates.foreach { update =>
      if summaryRevisions.get(update.id).forall(_ <= update.revision) then {
        summaryRevisions += update.id -> update.revision
        val next = SessionSummary(update.id, update.messageCount, update.agentIds, update.meta, update.info)
        // A title acknowledgement may be ahead of an older live metadata revision.
        val selected = liveSummaries.get(update.id) match {
          case Some(own) if own.meta.fold(0L)(_.revision) > next.meta.fold(0L)(_.revision) =>
            next.copy(meta = own.meta, info = own.info)
          case _ => next
        }
        liveSummaries += update.id -> selected
      }
    }
    state.update(s =>
      s.copy(
        sessions = SessionPresentation.sorted(
          (s.sessions.map(summary => summary.id -> summary).toMap ++ liveSummaries).values.toList
        ),
        listError = ""
      )
    )
  }

  private def refreshList(): Unit = if inventoryEnabled && mounted && visible && connected && inventory.isEmpty then {
    var initial = true
    val next = new SessionInventoryFeed(
      callback => client.subscribeEvents(callback, SubscriptionScope.Sessions()),
      updates => {
        if initial then { state.update(_.copy(sessions = Nil)); initial = false }
        mergeSummaries(updates)
      },
      error => state.update(_.copy(listError = error))
    )
    inventory = Some(next)
    next.start()
  }

  /** Merge metadata only: a title/archive response must not replace newer transcript, pending-work or composer state.
    */
  def acceptTitleInfo(snapshot: SessionState): Unit = {
    val id = snapshot.id.value
    def newer(meta: Option[fmgp.yallmo.orchestration.SessionMetadata]): Boolean =
      snapshot.meta.fold(0L)(_.revision) >= meta.fold(0L)(_.revision)
    state.update { s =>
      val conversations = s.conversations.get(id).fold(s.conversations) { c =>
        val updated = c.snapshot.map(current =>
          if newer(current.meta) then current.copy(meta = snapshot.meta, info = snapshot.info) else current
        )
        s.conversations.updated(id, c.copy(snapshot = updated))
      }
      val existing = liveSummaries.get(snapshot.id).orElse(s.sessions.find(_.id == snapshot.id))
      val summary = existing match {
        case Some(value) if newer(value.meta) => value.copy(meta = snapshot.meta, info = snapshot.info)
        case Some(value)                      => value
        case None                             =>
          snapshot.summary
      }
      liveSummaries += snapshot.id -> summary
      s.copy(
        conversations = conversations,
        sessions = SessionPresentation.sorted(s.sessions.filterNot(_.id == snapshot.id) :+ summary)
      )
    }
  }

  def draft(text: String): Unit = edit(state.now().active)(c =>
    if text == c.draft then c else c.copy(draft = text, draftVersion = c.draftVersion + 1)
  )

  def voiceTarget(selection: Option[(Int, Int)]): VoiceDraftTarget = {
    val s = state.now()
    VoiceDraftTarget(s.active, s.current.draft, s.current.draftVersion, selection)
  }

  def setBranchBusy(busy: Boolean): Unit = state.update(_.copy(branchBusy = busy))

  def setVoiceBusy(busy: Boolean): Unit = state.update(_.copy(voiceBusy = busy))

  /** Insert like typing when the captured range is still valid; otherwise append to the latest originating draft. A
    * version check also detects edits which happen to restore the original text. Never submit or redirect a result.
    */
  def insertTranscript(target: VoiceDraftTarget, text: String): Unit =
    state.now().conversations.get(target.conversation).foreach { c =>
      val range = target.selection.filter { (start, end) =>
        c.draftVersion == target.version && c.draft == target.draft && start >= 0 && end >= start && end <= c.draft.length
      }
      val (updated, cursor) = range match {
        case Some((start, end)) => (c.draft.take(start) + text + c.draft.drop(end), start + text.length)
        case None               =>
          val separator =
            if c.draft.nonEmpty && text.nonEmpty && !c.draft.last.isWhitespace && !text.head.isWhitespace then " "
            else ""
          val value = c.draft + separator + text
          (value, value.length)
      }
      edit(target.conversation)(_.copy(draft = updated, draftVersion = c.draftVersion + 1))
      voiceInsertions.emit(VoiceInsertion(target.conversation, updated, cursor))
    }

  def selectAgent(value: String): Unit = {
    val s = state.now()
    if s.currentPending.isEmpty && !s.branchBusy then
      edit(s.active)(_.copy(agent = s.agents.find(AgentId.value(_) == value), resetContinuation = true))
  }

  def resume(id: String): Unit = {
    state.update(s =>
      s.copy(
        active = id,
        conversations = s.conversations.updated(
          id,
          s.conversations
            .getOrElse(id, ChatConversation(creating = id.isEmpty, agent = s.defaultAgentId))
            .copy(resetContinuation = true, creating = id.isEmpty, nameCollision = false)
        )
      )
    )
    retire()
    attach()
  }

  /** Explicit read-only resubscription; successful baseline is required before authoring. */
  def reload(): Unit = if mounted && connected then { retire(); attach(reviewed = true) }

  /** New conversation is a local draft. Submission is the only remote authoring operation. */
  def newConversation(name: String): Unit = {
    val s = state.now()
    if s.enabled && s.pending.isEmpty && !s.voiceBusy then {
      val parsed = if name.trim.isEmpty then Right(None) else SessionId.from(name.trim).map(Some(_))
      parsed match {
        case Left(error) => notify(UiNotice(error, "warn"))
        case Right(id)   =>
          state.update(current =>
            current.copy(
              active = "",
              conversations = current.conversations.updated("", ChatConversation(agent = s.current.agent, name = id))
            )
          )
          retire()
          attach()
      }
    }
  }

  def send(): Unit = {
    val s = state.now()
    s.sendBlockedReason match {
      case Some(reason) => notify(UiNotice(reason, "warn"))
      case None         =>
        // Give the captured draft a stable key before authoring; the empty-key composer remains reusable.
        val key = if s.active.isEmpty then s.current.name.get.value else s.active
        if feedOwner == s.active then feedOwner = key
        state.update { current =>
          val conversations = current.conversations.updated(
            key,
            s.current.copy(draft = "", notice = "", newSubmitted = s.current.creating)
          )
          current.copy(
            active = key,
            pending = Some(
              ChatPendingTurn(
                key,
                initializedIdentity.get,
                s.current.draft,
                Option.when(connectionInfo.exists(_.methods.contains(TurnRecover.method)))(
                  java.util.UUID.randomUUID().toString
                ),
                connectionInfo.fold("")(_.serverInstanceId)
              )
            ),
            conversations = if key == s.active then conversations
            else conversations.updated("", ChatConversation(agent = current.defaultAgentId))
          )
        }
        submit(key)
    }
  }

  private def submit(id: String): Unit = {
    val s = state.now()
    val conversation = s.conversations(id)
    val params = TurnSubmit.Params(
      if conversation.creating then TurnSubmit.Target.New(conversation.name)
      else TurnSubmit.Target.Existing(conversation.snapshot.map(_.id).getOrElse(SessionId.unsafe(id))),
      conversation.agent.get,
      AgentTask(s.pending.get.prompt),
      s.pending.get.author,
      conversation.snapshot.flatMap(_.messages.lastOption.map(_.id)),
      conversation.resetContinuation,
      s.pending.get.recoveryId
    )
    edit(id)(_.copy(resetContinuation = false, loading = false, notice = ""))
    client.submitTurn(params).onComplete { result =>
      val unknown = result match {
        case Failure(error: OrchestratorWSClient.RpcException) => !TurnSubmit.isKnownRejection(error.error.code)
        case Failure(_)                                        => true
        case _                                                 => false
      }
      if unknown && state.now().pending.exists(_.recoveryId.nonEmpty) then {
        state.update(s => s.copy(pending = s.pending.map(_.copy(recovering = true))))
        edit(id)(
          _.copy(notice =
            "Connection interrupted. Recovering the original turn's status; the prompt will not be resent."
          )
        )
        recoverPending()
      } else complete(id, params, result)
    }
  }

  /** Poll only the read-only status endpoint. The original turn.submit is never resent. */
  private def recoverPending(): Unit = state.now().pending.filter(_.recovering).foreach { pending =>
    if connected && !recoveryReading && cancelRecovery.isEmpty then {
      val sameServer = connectionInfo
        .exists(info => info.serverInstanceId == pending.serverInstance && info.methods.contains(TurnRecover.method))
      if !sameServer then finishRecovery(pending, TurnRecover.Result.Unknown())
      else {
        val version = recoveryVersion
        recoveryReading = true
        client.recoverTurn(pending.recoveryId.get).onComplete { result =>
          if version == recoveryVersion && connected && state.now().pending.contains(pending) then {
            recoveryReading = false
            result match {
              case Success(_: TurnRecover.Result.Running) =>
                recoveryFailures = 0
                edit(pending.conversation)(
                  _.copy(notice =
                    "Reconnected. The original turn is still running; following saved progress. No prompt was resent."
                  )
                )
                scheduleRecovery(version)
              case Success(terminal)                             => finishRecovery(pending, terminal)
              case Failure(_: OrchestratorWSClient.RpcException) =>
                finishRecovery(pending, TurnRecover.Result.Unknown())
              case Failure(_) =>
                recoveryFailures += 1
                if recoveryFailures >= 3 then finishRecovery(pending, TurnRecover.Result.Unknown())
                else scheduleRecovery(version)
            }
          }
        }
      }
    }
  }

  private def scheduleRecovery(version: Long): Unit = {
    cancelRecovery = Some(
      schedule(
        2000,
        () => {
          if version == recoveryVersion && connected then {
            cancelRecovery = None
            recoverPending()
          }
        }
      )
    )
  }

  private def finishRecovery(pending: ChatPendingTurn, status: TurnRecover.Result): Unit = {
    stopRecoveryRead()
    recoveryFailures = 0
    val succeeded = status.isInstanceOf[TurnRecover.Result.Succeeded]
    val notice = status match {
      case _: TurnRecover.Result.Succeeded =>
        "Connection recovered. The original turn completed; refreshing saved history. No prompt was resent."
      case _: TurnRecover.Result.Failed =>
        "Connection recovered. The original turn failed. Review refreshed history before manually sending again."
      case _ =>
        "Turn status unavailable (server changed, record expired, or submission not observed). It may still be running. Review saved history before manually resending; do not duplicate the turn."
    }
    edit(pending.conversation)(c =>
      c.copy(
        draft = if !succeeded && c.draft.isEmpty then pending.prompt else c.draft,
        reviewRequired = !succeeded,
        reloadRequired = true,
        feedReady = false,
        resetContinuation = c.resetContinuation || !succeeded,
        notice = if succeeded then "" else notice
      )
    )
    state.update(_.copy(pending = None))
    notify(UiNotice(notice, if succeeded then "info" else "warn"))
    // Recover canonical history, never a result snapshot or an auto-read/replayed completion event.
    if state.now().active == pending.conversation then { retire(); attach() }
  }

  private def complete(id: String, params: TurnSubmit.Params, result: Try[TurnOutcome]): Unit = {
    // Terminal replies resolve execution bookkeeping, never overwrite a newer event-owned transcript.
    val conversation = state.now().conversations(id)
    val recoveryDraft = if conversation.draft.isEmpty then params.task.prompt else conversation.draft
    val outcome = result match {
      case Success(TurnOutcome.Succeeded(snapshot, _)) =>
        val head = snapshot.head
          .filterNot(id => conversation.snapshot.exists(_.messages.exists(_.id == id)))
        conversation.copy(creating = false, terminalHead = head)
      case Success(TurnOutcome.Failed(acceptance, _, error)) =>
        notify(UiNotice(s"Turn failed: ${error.message}. Draft retained; reload history before resending.", "error"))
        conversation.copy(
          draft = recoveryDraft,
          reloadRequired = true,
          reviewRequired = true,
          resetContinuation = true,
          notice = if conversation.snapshot.nonEmpty then
            s"${error.message} (prompt: $acceptance). Draft retained. Reload history before manually sending again."
          else
            s"${error.message} (prompt: $acceptance). Draft retained. Inspect the session list and resume any saved conversation before manually resending."
        )
      case Failure(error: OrchestratorWSClient.RpcException) if TurnSubmit.isKnownRejection(error.error.code) =>
        notify(UiNotice(s"Turn rejected: ${error.getMessage}. Reload history before resending.", "error"))
        conversation.copy(
          draft = recoveryDraft,
          reloadRequired = conversation.snapshot.nonEmpty,
          creating = params.target.isInstanceOf[TurnSubmit.Target.New],
          newSubmitted = false,
          nameCollision = params.target.isInstanceOf[TurnSubmit.Target.New] && conversation.snapshot.nonEmpty,
          reviewRequired = true,
          resetContinuation = true,
          notice = s"${error.getMessage}. Review the request before manually sending again."
        )
      case Failure(error) =>
        notify(
          UiNotice(
            s"Turn result unknown: ${error.getMessage}. It may still be running; reconnect and reload history.",
            "error"
          )
        )
        conversation.copy(
          draft = recoveryDraft,
          reloadRequired = true,
          reviewRequired = true,
          resetContinuation = true,
          notice =
            s"Result unknown: ${error.getMessage}. The turn may still be running. Inspect the session list and resume the saved conversation before manually resending; do not duplicate a running turn."
        )
    }
    val succeeded = result.toOption.exists(_.isInstanceOf[TurnOutcome.Succeeded])
    val reconcilePublication = succeeded && (outcome.terminalHead.nonEmpty || outcome.serverPending.nonEmpty)
    val updated = outcome.copy(
      feedReady = outcome.feedReady && succeeded && !reconcilePublication,
      serverPending = if succeeded then outcome.serverPending else Nil,
      reloadRequired = outcome.reloadRequired || !outcome.feedReady || reconcilePublication,
      publicationPending = reconcilePublication
    )
    if !succeeded && feedOwner == id then retire()
    state.update(s => s.copy(pending = None, conversations = s.conversations.updated(id, updated)))
    // Give the ordered live feed time to catch up with the independently delivered reply. Only a genuinely
    // stalled/unpublished outcome needs one fresh baseline; normal reply-before-event ordering must not reload history.
    if reconcilePublication && state.now().active == id && mounted && visible && connected then {
      stopPublicationRead()
      val version = publicationVersion
      cancelPublication = Some(
        schedule(
          2000,
          () => {
            if version == publicationVersion then {
              cancelPublication = None
              if state
                  .now()
                  .active == id && state.now().conversations(id).publicationPending && mounted && visible && connected
              then {
                retire()
                attach()
              }
            }
          }
        )
      )
    }
    result match {
      case Success(TurnOutcome.Succeeded(_, answer)) =>
        completedReplies.emit(CompletedChatReply(id, answer.text))
      case _ => ()
    }
    // Inventory is independently subscribed: terminal replies never refetch session lists or history.
  }
}
