package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.{EventBus, Var}
import fmgp.yallmo.model.{AgentId, ClientCapabilities, MessageId}
import fmgp.yallmo.orchestration.{AgentTask, EventSession, GenerationContext, SessionId, SessionSummary}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

private[webharness] enum ToolCheck {
  case Ready, Checking, Failed
}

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
    notice: String = "",
    failure: Option[ChatFailure] = None,
    toolCheck: ToolCheck = ToolCheck.Ready,
    moveToCheck: Option[MessageId] = None,
    recoveredHead: Option[MessageId] = None
)

/** In-memory only. A recovered failure acquires its head from the first fresh scoped baseline. */
private[webharness] final case class ChatFailure(
    head: Option[MessageId],
    agent: AgentId,
    priorHead: Option[MessageId] = None
)

/** A button captures its source and head. A late click cannot silently retarget another conversation or a newer turn.
  */
private[webharness] final case class ChatGeneration(
    source: SessionId,
    head: MessageId,
    mode: TurnGenerate.Mode,
    originalAgent: Option[AgentId],
    retry: Boolean = false
) {
  def label: String = mode match {
    case TurnGenerate.Mode.Continue      => if retry then "Retry" else "Continue"
    case _: TurnGenerate.Mode.Regenerate => "Regenerate"
  }
}

private[webharness] object ChatGeneration {
  def actions(session: SessionSnapshot, failure: Option[ChatFailure]): Map[MessageId, ChatGeneration] = {
    if session.toolRecovery.nonEmpty then return Map.empty
    val visible = session.messages.reverseIterator.find(_.role != "workspace_changed")
    session.messages.lastOption match {
      case None       => Map.empty
      case Some(last) =>
        val actions = Map.newBuilder[MessageId, ChatGeneration]
        val answers = GenerationContext.regeneratableAnswers(session.messages.iterator.map { message =>
          GenerationContext.Segment(message.id, message.role, message.phase, message.content, message.blobIds.nonEmpty)
        })
        session.messages.foreach { message =>
          if answers.contains(message.id) then
            actions += message.id -> ChatGeneration(
              session.id,
              last.id,
              TurnGenerate.Mode.Regenerate(message.id),
              Some(message.agentId)
            )
        }
        visible.filter(row => session.canContinue && (row.role == "user" || row.role == "tool_result")).foreach { row =>
          val failed = failure.filter(_.head.contains(last.id))
          val original = failed.map(_.agent).orElse(Option.when(row.role != "user")(row.agentId))
          actions += row.id -> ChatGeneration(
            session.id,
            last.id,
            TurnGenerate.Mode.Continue,
            original,
            failed.nonEmpty
          )
        }
        actions.result()
    }
  }
}

/** One captured request, independent of subsequent draft edits and route changes. */
private[webharness] final case class ChatPendingTurn(
    conversation: String,
    request: TurnSubmit.Params | TurnGenerate.Params,
    serverInstance: String,
    recovering: Boolean = false,
    graphDestination: Option[String => Unit] = None,
    startedAtNanos: Long = System.nanoTime()
) {
  def agent: AgentId = request match {
    case p: TurnSubmit.Params   => p.agentId
    case p: TurnGenerate.Params => p.agentId
  }
  def recoveryId: Option[String] = request match {
    case p: TurnSubmit.Params   => p.recoveryId
    case p: TurnGenerate.Params => p.recoveryId
  }
}

private[webharness] final case class ChatState(
    active: String = "",
    conversations: Map[String, ChatConversation] = Map("" -> ChatConversation()),
    sessions: List[SessionSummary] = Nil,
    agents: List[AgentId] = Nil,
    defaultAgentId: Option[AgentId] = None,
    enabled: Boolean = false,
    generationEnabled: Boolean = false,
    rewindEnabled: Boolean = false,
    moving: Option[SessionId] = None,
    // A captured turn belongs to its stable source, not to the selected composer or mounted view.
    pending: Map[String, ChatPendingTurn] = Map.empty,
    // Observing a server reservation never creates local submission/recovery ownership.
    activitySupported: Boolean = false,
    activityReady: Boolean = false,
    activityError: String = "",
    running: Set[String] = Set.empty,
    voiceBusy: Boolean = false,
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
  def currentPending: Option[ChatPendingTurn] =
    pending.get(active).orElse(current.name.flatMap(id => pending.get(id.value)))

  /** Unknown activity after disconnect/gap is not an idle observation. Local pending ownership stays separate. */
  def sessionBusy(id: String): Boolean = pending.contains(id) ||
    (activitySupported && (!activityReady || running.contains(id)))

  def currentRunning: Boolean = running.contains(current.name.fold(active)(_.value))

  /** Whether a nonblank draft needs a valid configured agent, used for the inline Send warning. */
  def needsAgent: Boolean = current.draft.trim.nonEmpty && !current.agent.exists(agents.contains)

  /** First reason Send cannot proceed, shared by the button gate and rejected-keyboard-send notifications. */
  private def executionBlockedReason: Option[String] =
    if !enabled then Some("Reconnect to a chat-enabled server before sending.")
    else if moving.nonEmpty then Some("Wait for the conversation move to finish.")
    else if voiceBusy then Some("Finish or discard dictation before sending.")
    else if currentPending.nonEmpty then Some("Wait for this conversation's pending turn to finish before sending.")
    else if activitySupported && !activityReady then
      Some(if activityError.nonEmpty then activityError else "Wait for server activity to synchronize before sending.")
    else if currentRunning then Some("This conversation is running. Wait for it to finish before sending.")
    else if current.nameCollision then
      Some("That conversation name already exists. Explicitly resume it or choose another name.")
    else if current.terminalHead.nonEmpty then Some("Wait for canonical history to reconcile the completed turn.")
    else if !current.feedReady then Some("Wait for the live session subscription before sending.")
    else if current.loading then Some("Wait for history to load before sending.")
    else if current.toolCheck == ToolCheck.Checking then Some("Wait for tool history to be checked.")
    else if current.toolCheck == ToolCheck.Failed then Some("Reload history to verify the current head.")
    else if current.reviewRequired || current.reloadRequired || (!current.creating && current.snapshot.isEmpty) then
      Some("Reload history and review the transcript before sending again.")
    else None

  def toolRecovery: Option[ToolRecovery] = current.snapshot.filter(_.id.value == active).flatMap(_.toolRecovery)

  def rewind: Option[ToolRecovery.Rewind] = toolRecovery.collect {
    case point: ToolRecovery.Rewind
        if rewindEnabled && executionBlockedReason.isEmpty && !current.creating &&
          !current.publicationPending && current.serverPending.isEmpty =>
      point
  }

  def sendBlockedReason: Option[String] = executionBlockedReason.orElse(toolRecovery.map(_.guidance)).orElse {
    if current.draft.trim.isEmpty then Some("Write a message before sending.")
    else if needsAgent then Some("Choose an agent before sending.")
    else None
  }

  def canGenerate: Boolean =
    generationEnabled && toolRecovery.isEmpty && executionBlockedReason.isEmpty && !current.creating &&
      !current.publicationPending && current.serverPending.isEmpty && agents.nonEmpty

  /** A bare Graph message has no mounted Chat feed. Its confirmed graph path supplies the history, but existing
    * per-session review and publication guards still apply, even if a different composer is active.
    */
  def canGenerateFromGraph(action: ChatGeneration): Boolean =
    enabled && generationEnabled && agents.nonEmpty && !sessionBusy(
      action.source.value
    ) && moving.isEmpty && !voiceBusy &&
      conversations
        .get(action.source.value)
        .forall(c =>
          !c.snapshot.flatMap(_.toolRecovery).exists(_.observedHead == action.head) &&
            !c.reviewRequired && !c.publicationPending && c.terminalHead.isEmpty && c.serverPending.isEmpty && !c.loading
        )

  /** Only the canonical feed can supply these actions. Neither pending cards nor inventory summaries qualify. */
  def generationActions: Map[MessageId, ChatGeneration] = {
    val snapshot =
      current.snapshot.filter(s => enabled && generationEnabled && s.id.value == active && s.historyHead.isEmpty)
    snapshot.fold(Map.empty[MessageId, ChatGeneration])(ChatGeneration.actions(_, current.failure))
  }

  /** Sending is allowed only when connection, pending-work, history, draft and agent checks all pass. */
  def canSend: Boolean = sendBlockedReason.isEmpty
}

/** A successful local submission, never a history load. Its acknowledged head need not be an assistant message; match
  * both identity and content before labelling a card as playing.
  */
private[webharness] final case class CompletedChatReply(conversation: String, text: String, head: Option[MessageId]) {
  def matches(chat: String, message: MessageSnapshot): Boolean =
    chat == conversation && head.contains(message.id) && message.role == "assistant" && message.content.contains(text)
}

private[webharness] object ChatModel {

  /** Reply rendering in the Vite app: voice controls and blob downloads are not reply media renderers. */
  private val renderingCapabilities = ClientCapabilities(
    markdown = true,
    mermaid = true,
    latex = false,
    images = false,
    video = false,
    audio = false,
    interactiveHtml = false
  )
}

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
  // Application-owned, including Graph with Live paused; the read-only Explorer opts out.
  private var activityEnabled = true
  private var activityFeed = Option.empty[SessionInventoryFeed]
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
  private var recoveryReading = Set.empty[String]
  private var recoveryFailures = Map.empty[String, Int]
  private var cancelRecovery = Map.empty[String, () => Unit]
  // Publication reconciliation belongs to the single mounted feed, unlike application-owned turn recovery.
  private var cancelPublication = Option.empty[() => Unit]
  private var publicationVersion = 0L

  private def stopPublicationRead(): Unit = {
    publicationVersion += 1
    cancelPublication.foreach(_())
    cancelPublication = None
  }

  private def stopRecoveryRead(): Unit = {
    recoveryVersion += 1
    recoveryReading = Set.empty
    cancelRecovery.values.foreach(_())
    cancelRecovery = Map.empty
  }

  private def stopRecoveryRead(id: String): Unit = {
    recoveryReading -= id
    recoveryFailures -= id
    cancelRecovery.get(id).foreach(_())
    cancelRecovery -= id
  }

  private var inspectionVersion = 0L
  private var cancelInspection = Option.empty[() => Unit]
  private var moveVersion = 0L

  private def stopInspection(): Unit = {
    inspectionVersion += 1
    cancelInspection.foreach(_())
    cancelInspection = None
  }

  /** A feed revision proves ancestry, not execution ownership. Only a fresh read of that same head can offer a move. */
  private def inspectTools(snapshot: SessionSnapshot): Unit = {
    val version = inspectionVersion
    val id = snapshot.id
    val head = snapshot.messages.lastOption.map(_.id)
    def current: Boolean = version == inspectionVersion && state.now().active == id.value &&
      state.now().current.snapshot.exists(s => s.id == id && s.messages.lastOption.map(_.id) == head)
    def read(): Unit = if current then {
      client.sessionState(id).onComplete {
        case Success(result)
            if current && result.id == id && result.head == head && result.toolRecovery
              .forall(r => head.contains(r.observedHead)) =>
          edit(id.value)(c =>
            c.copy(toolCheck = ToolCheck.Ready, snapshot = c.snapshot.map(_.copy(toolRecovery = result.toolRecovery)))
          )
          // Ownership can end without a final publication (e.g. failed cleanup).
          if result.toolRecovery.exists(_.isInstanceOf[ToolRecovery.Active]) && current then
            cancelInspection = Some(schedule(2000, () => read()))
        case _ if current =>
          edit(id.value)(_.copy(toolCheck = ToolCheck.Failed))
        case _ => ()
      }
    }
    read()
  }

  /** Confirm the reviewed observation once. Even a failed reply may mean the server committed the move. */
  def confirmRewind(id: SessionId, point: ToolRecovery.Rewind): Unit = {
    val s = state.now()
    if s.active == id.value && s.rewind.contains(point) && s.current.snapshot.exists { snapshot =>
        snapshot.messages.lastOption.exists(_.id == point.observedHead) &&
        snapshot.messages.lift(snapshot.messages.size - point.excludedCount - 1).exists(_.id == point.targetHead)
      }
    then {
      moveVersion += 1
      val version = moveVersion
      stopInspection()
      state.update(_.copy(moving = Some(id)))
      edit(id.value)(
        _.copy(
          moveToCheck = Some(point.targetHead),
          failure = None,
          resetContinuation = true,
          notice = "Moving conversation back…"
        )
      )
      client
        .moveSessionHead(SessionsMoveHead.Params(id, Some(point.observedHead), point.targetHead, Some(true)))
        .onComplete { _ =>
          if version == moveVersion then finishMove(id)
        }
    }
  }

  private def finishMove(id: SessionId): Unit = {
    moveVersion += 1
    val selected = state.now().active == id.value
    if selected then retire()
    edit(id.value)(_.copy(reloadRequired = true, notice = "Checking the saved conversation head…"))
    state.update(_.copy(moving = None))
    if selected then attach()
  }

  private def retire(): Unit = {
    stopInspection()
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
      .getOrElse(SessionId.fresh())
    edit(key)(_.copy(name = Some(target)))
    feedOwner = key
    val terminalAtSubscribe = s.current.terminalHead
    val next = new ChatSessionFeed(
      target,
      (scope, callback) => client.subscribeEvents(callback, scope),
      value => {
        val previous = state.now().conversations(feedOwner)
        val changed = value.baseline || previous.snapshot.flatMap(_.messages.lastOption.map(_.id)) !=
          value.snapshot.flatMap(
            _.messages.lastOption.map(_.id)
          ) || previous.serverPending.nonEmpty && value.pending.isEmpty
        val check = changed && !value.loading && value.error.isEmpty && connectionInfo.exists(
          _.methods.contains(SessionsState.method)
        ) &&
          value.snapshot.exists(s => s.id.value == feedOwner && s.messages.nonEmpty)
        if changed || value.loading || value.error.nonEmpty then stopInspection()
        val baseline = value.baseline && !value.loading && value.error.isEmpty
        val head = value.snapshot.flatMap(_.messages.lastOption.map(_.id))
        val checkedMove = previous.moveToCheck.filter(_ => baseline && state.now().moving.isEmpty)
        val moved = checkedMove.exists(head.contains)
        edit(feedOwner) { c =>
          val collision = c.creating && !c.newSubmitted && value.snapshot.nonEmpty
          val converged = c.terminalHead.exists(head => value.snapshot.exists(_.messages.exists(_.id == head))) ||
            (value.baseline && !value.loading && value.error.isEmpty && value.snapshot.nonEmpty && terminalAtSubscribe == c.terminalHead)
          val reconciled = c.publicationPending && (c.terminalHead.isEmpty || converged) &&
            !value.loading && value.error.isEmpty && value.pending.isEmpty
          val failure = c.failure.flatMap { failed =>
            if value.loading || value.error.nonEmpty then Some(failed)
            else if failed.head.isEmpty && baseline then
              // A recovered submit failure can also mean pre-admission rejection. Do not mark the previous prompt.
              head.filterNot(failed.priorHead.contains).map(id => failed.copy(head = Some(id)))
            else Option.when(failed.head == head)(failed)
          }
          val observed = value.snapshot.map { snapshot =>
            if changed then snapshot else snapshot.copy(toolRecovery = c.snapshot.flatMap(_.toolRecovery))
          }
          c.copy(
            toolCheck =
              if check && !collision then ToolCheck.Checking else if changed then ToolCheck.Ready else c.toolCheck,
            moveToCheck = if checkedMove.nonEmpty then None else c.moveToCheck,
            recoveredHead = checkedMove.orElse(c.recoveredHead).filter(head.contains),
            snapshot =
              if collision then c.snapshot else if baseline then observed else observed.orElse(c.snapshot),
            failure = failure,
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
            notice = if moved then ""
            else if checkedMove.nonEmpty then
              "Move not confirmed. Review the refreshed history before deciding whether to move back."
            else if collision then
              "That conversation name already exists. Explicitly resume it or choose another name. Your New draft is retained."
            else
              value.error.getOrElse(
                if failure.isEmpty && (c.failure.exists(_.head.nonEmpty) || (reviewed && baseline)) then ""
                else c.notice
              )
          )
        }
        if moved then notify(UiNotice("Conversation moved back. Recovery ran no tools. Continue or send a new prompt."))
        if check && !state.now().current.nameCollision then value.snapshot.foreach(inspectTools)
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
    stopActivity()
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
        generationEnabled = info.identity.role == Role.Operator && info.methods.contains(TurnGenerate.method),
        rewindEnabled = info.identity.role == Role.Operator && info.methods.contains(SessionsMoveHead.method),
        activitySupported =
          info.methods.contains(SessionsActivity.method) && info.methods.contains(EventsSubscribe.method),
        agents = agents,
        defaultAgentId = defaultAgent,
        // Reconnecting must preserve explicit selections, including a deliberately cleared selection.
        conversations = if firstConnection then
          s.conversations.map { case (key, c) => key -> c.copy(agent = c.agent.orElse(defaultAgent)) }
        else s.conversations
      )
    )
    startActivity()
    if inventoryEnabled then refreshList()
    if !refreshSessions then retire()
    attach()
    recoverPending()
  }

  def disable(): Unit = {
    connected = false
    state.now().moving.foreach(finishMove)
    stopRecoveryRead()
    stopInventory()
    stopActivity()
    retire()
    // Keep the negotiated capability for a late disconnect callback; enabled gates all actions.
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

  def setActivityEnabled(enabled: Boolean): Unit = if activityEnabled != enabled then {
    activityEnabled = enabled
    if enabled then startActivity() else stopActivity()
  }

  private def stopActivity(): Unit = {
    activityFeed.foreach(_.stop())
    activityFeed = None
    state.update(_.copy(activityReady = false, running = Set.empty, activityError = ""))
  }

  private def startActivity(): Unit = if activityEnabled && connected && state.now().activitySupported && activityFeed.isEmpty then {
    val next = new SessionInventoryFeed(
      callback => client.subscribeEvents(callback, SubscriptionScope.Sessions(), activity = true),
      _ => (),
      _ =>
        state.update(
          _.copy(
            activityReady = false,
            running = Set.empty,
            activityError = "Server activity unavailable. Reload history or reconnect before continuing."
          )
        ),
      activity = Some { snapshot =>
        val previous = state.now()
        state.update(_.copy(activityReady = true, running = snapshot.running.map(_.value).toSet, activityError = ""))
        val current = state.now()
        // A release can occur without a pointer publication (failed tools/head mutation, for example).
        if previous.currentRunning && !current.currentRunning && mounted && visible && current.current.feedReady &&
          connectionInfo.exists(_.methods.contains(SessionsState.method))
        then
          current.current.snapshot.foreach { session =>
            stopInspection()
            edit(current.active)(_.copy(toolCheck = ToolCheck.Checking))
            inspectTools(session)
          }
      }
    )
    activityFeed = Some(next)
    next.start()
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
    if s.currentPending.isEmpty then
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
  def reload(): Unit = if mounted && connected then {
    if state.now().activitySupported && !state.now().activityReady then { stopActivity(); startActivity() }
    retire()
    attach(reviewed = true)
  }

  /** New conversation is a local draft until its first submission. */
  def newConversation(name: String): Unit = {
    val s = state.now()
    if s.enabled && !s.voiceBusy then {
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

  private def newRecoveryId: Option[String] =
    Option.when(connectionInfo.exists(_.methods.contains(TurnRecover.method)))(java.util.UUID.randomUUID().toString)

  def send(): Unit = {
    val s = state.now()
    s.sendBlockedReason match {
      case Some(reason) => notify(UiNotice(reason, "warn"))
      case None         =>
        // Give the captured draft a stable key before authoring; the empty-key composer remains reusable.
        val key = if s.active.isEmpty then s.current.name.get.value else s.active
        val params = TurnSubmit.Params(
          if s.current.creating then TurnSubmit.Target.New(s.current.name)
          else TurnSubmit.Target.Existing(s.current.snapshot.get.id),
          s.current.agent.get,
          AgentTask(s.current.draft),
          initializedIdentity.get,
          s.current.snapshot.flatMap(_.messages.lastOption.map(_.id)),
          s.current.resetContinuation,
          newRecoveryId,
          clientCapabilities = Some(ChatModel.renderingCapabilities)
        )
        val pending = ChatPendingTurn(key, params, connectionInfo.get.serverInstanceId)
        if feedOwner == s.active then feedOwner = key
        state.update { current =>
          val conversations = current.conversations.updated(
            key,
            s.current.copy(
              draft = "",
              notice = "",
              failure = None,
              newSubmitted = s.current.creating,
              resetContinuation = false
            )
          )
          current.copy(
            active = key,
            pending = current.pending.updated(key, pending),
            conversations = if key == s.active then conversations
            else conversations.updated("", ChatConversation(agent = current.defaultAgentId))
          )
        }
        client.submitTurn(params).onComplete { result =>
          if owns(pending) && !recoverInterrupted(pending, result) then complete(key, params, result)
        }
    }
  }

  def generate(action: ChatGeneration, agent: AgentId): Unit = {
    val s = state.now()
    if s.canGenerate && s.agents.contains(agent) && s.generationActions.valuesIterator.contains(action) then {
      startGeneration(action, agent, None)
    }
  }

  /** The inspector owns only destination navigation. A route change or new selection retires that callback, not this
    * captured request or its recovery bookkeeping.
    */
  def generateFromGraph(action: ChatGeneration, agent: AgentId, destination: String => Unit): Unit = {
    val s = state.now()
    if s.canGenerateFromGraph(action) && s.agents.contains(agent) then startGeneration(action, agent, Some(destination))
  }

  private def startGeneration(
      action: ChatGeneration,
      agent: AgentId,
      graphDestination: Option[String => Unit]
  ): Unit = {
    val source = action.source.value
    val params =
      TurnGenerate.Params(action.source, action.mode, action.head, agent, initializedIdentity.get, newRecoveryId)
    val pending =
      ChatPendingTurn(source, params, connectionInfo.get.serverInstanceId, graphDestination = graphDestination)
    state.update { current =>
      val conversation =
        current.conversations.getOrElse(source, ChatConversation(creating = false, agent = current.defaultAgentId))
      current.copy(
        pending = current.pending.updated(source, pending),
        conversations = current.conversations.updated(source, conversation.copy(notice = "", failure = None))
      )
    }
    client.generateTurn(params).onComplete { result =>
      if owns(pending) && !recoverInterrupted(pending, result) then
        result match {
          case Success(GenerationOutcome.Succeeded(session, answer)) =>
            finishGeneration(params, Some(session.id), session.head, None, Some(answer.text))
          case Success(GenerationOutcome.Failed(session, error)) =>
            finishGeneration(params, session.map(_.id), session.flatMap(_.head), Some(error), None)
          case Failure(error: OrchestratorWSClient.RpcException) if TurnGenerate.isKnownRejection(error.error.code) =>
            requireReview(
              source,
              s"Generation rejected: ${error.getMessage}. Reload history to review the saved context."
            )
          case Failure(_) => requireReview(source, unknownNotice)
        }
    }
  }

  private def owns(turn: ChatPendingTurn): Boolean = state.now().pending.get(turn.conversation).contains(turn)

  private def recoverInterrupted(pending: ChatPendingTurn, result: Try[?]): Boolean = {
    val unknown = result match {
      case Failure(error: OrchestratorWSClient.RpcException) => !TurnSubmit.isKnownRejection(error.error.code)
      case Failure(_)                                        => true
      case _                                                 => false
    }
    val recover = unknown && pending.recoveryId.nonEmpty
    if recover then {
      state.update(s => s.copy(pending = s.pending.updated(pending.conversation, pending.copy(recovering = true))))
      edit(pending.conversation)(
        _.copy(notice = "Connection interrupted. Checking the original turn's status; no request will be replayed.")
      )
      recoverPending()
    }
    recover
  }

  /** Poll only the read-only status endpoint. The original mutation is never resent. */
  private def recoverPending(): Unit = state.now().pending.values.filter(_.recovering).toList.foreach { pending =>
    val id = pending.conversation
    if connected && !recoveryReading.contains(id) && !cancelRecovery.contains(id) then {
      val sameServer = connectionInfo
        .exists(info => info.serverInstanceId == pending.serverInstance && info.methods.contains(TurnRecover.method))
      if !sameServer then finishRecovery(pending, TurnRecover.Result.Unknown())
      else {
        val version = recoveryVersion
        recoveryReading += id
        client.recoverTurn(pending.recoveryId.get).onComplete { result =>
          if version == recoveryVersion && connected && owns(pending) then {
            recoveryReading -= id
            result match {
              case Success(_: TurnRecover.Result.Running) =>
                recoveryFailures -= id
                edit(pending.conversation)(
                  _.copy(notice =
                    "Reconnected. The original turn is still running; following saved progress. No prompt was resent."
                  )
                )
                scheduleRecovery(version, pending)
              case Success(terminal)                             => finishRecovery(pending, terminal)
              case Failure(_: OrchestratorWSClient.RpcException) =>
                finishRecovery(pending, TurnRecover.Result.Unknown())
              case Failure(_) =>
                val failures = recoveryFailures.getOrElse(id, 0) + 1
                recoveryFailures = recoveryFailures.updated(id, failures)
                if failures >= 3 then finishRecovery(pending, TurnRecover.Result.Unknown())
                else scheduleRecovery(version, pending)
            }
          }
        }
      }
    }
  }

  private def scheduleRecovery(version: Long, pending: ChatPendingTurn): Unit = {
    val id = pending.conversation
    cancelRecovery = cancelRecovery.updated(
      id,
      schedule(
        2000,
        () => {
          if version == recoveryVersion && connected && owns(pending) then {
            cancelRecovery -= id
            recoverPending()
          }
        }
      )
    )
  }

  private val unknownNotice =
    "Turn status unavailable. It may still be running. Reload and review saved conversations; do not duplicate the turn."

  private def requireReview(id: String, notice: String): Unit = {
    edit(id)(_.copy(reviewRequired = true, reloadRequired = true, resetContinuation = true, notice = notice))
    stopRecoveryRead(id)
    state.update(s => s.copy(pending = s.pending - id))
    notify(UiNotice(notice, "warn"))
  }

  private def finishRecovery(pending: ChatPendingTurn, status: TurnRecover.Result): Unit = {
    stopRecoveryRead(pending.conversation)
    val failed = "Connection recovered. The original turn failed. Review saved history."
    pending.request match {
      case params: TurnGenerate.Params =>
        status match {
          case TurnRecover.Result.Succeeded(destination) => finishGeneration(params, destination, None, None, None)
          case TurnRecover.Result.Failed(destination)    =>
            finishGeneration(params, destination, None, Some(ApplicationError("execution_failed", failed)), None)
          case _ => requireReview(pending.conversation, unknownNotice)
        }
      case params: TurnSubmit.Params =>
        val succeeded = status.isInstanceOf[TurnRecover.Result.Succeeded]
        val notice = status match {
          case _: TurnRecover.Result.Succeeded =>
            "Connection recovered. The original turn completed; refreshing saved history. No prompt was resent."
          case _: TurnRecover.Result.Failed => failed
          case _                            => unknownNotice
        }
        val supportsGeneration = state.now().generationEnabled
        edit(pending.conversation)(c =>
          c.copy(
            draft = if !succeeded && !supportsGeneration && c.draft.isEmpty then params.task.prompt else c.draft,
            reviewRequired = !succeeded,
            reloadRequired = true,
            feedReady = false,
            resetContinuation = c.resetContinuation || !succeeded,
            notice = if succeeded then "" else notice,
            failure = Option.when(supportsGeneration && status.isInstanceOf[TurnRecover.Result.Failed])(
              ChatFailure(None, params.agentId, params.expectedHead)
            )
          )
        )
        state.update(s => s.copy(pending = s.pending - pending.conversation))
        notify(UiNotice(notice, if succeeded then "info" else "warn"))
        // Recover canonical history, never a result snapshot or an auto-read/replayed completion event.
        if state.now().active == pending.conversation then { retire(); attach() }
    }
  }

  private def finishGeneration(
      params: TurnGenerate.Params,
      destination: Option[SessionId],
      head: Option[MessageId],
      error: Option[ApplicationError],
      answer: Option[String]
  ): Unit = {
    val source = params.source.value
    val validDestination = params.mode match {
      case TurnGenerate.Mode.Continue      => destination.filter(_ == params.source)
      case _: TurnGenerate.Mode.Regenerate => destination.filterNot(_ == params.source)
    }
    validDestination match {
      case None =>
        requireReview(source, error.fold(unknownNotice)(e => s"${e.message} Reload and review saved conversations."))
      case Some(id) =>
        val graphDestination = state.now().pending.get(source).flatMap(_.graphDestination)
        finishSavedTurn(source, id.value, params.agentId, head, error)
        graphDestination.foreach(_(id.value))
        answer.foreach(text => completedReplies.emit(CompletedChatReply(id.value, text, head)))
    }
  }

  /** A terminal state identifies where to subscribe, never supplies transcript data. The user may already be elsewhere.
    */
  private def finishSavedTurn(
      source: String,
      target: String,
      agent: AgentId,
      head: Option[MessageId],
      error: Option[ApplicationError]
  ): Unit = {
    val s = state.now()
    val follow =
      s.active == target || (s.active == source && inventoryEnabled && s.pending
        .get(source)
        .forall(_.graphDestination.isEmpty))
    val unknown = error.exists(_.code == "execution_unknown")
    val notice = error.fold("")(e => if unknown then s"${e.message} Reload and review saved history." else e.message)
    if follow then retire()
    state.update { state =>
      val conversation = state.conversations.getOrElse(target, ChatConversation(agent = Some(agent)))
      val saved = conversation.copy(
        creating = false,
        newSubmitted = false,
        feedReady = false,
        reloadRequired = true,
        reviewRequired = unknown,
        resetContinuation = conversation.agent != Some(agent) || error.nonEmpty,
        serverPending = Nil,
        notice = notice,
        failure = Option.when(error.nonEmpty && !unknown)(ChatFailure(head, agent))
      )
      val conversations =
        state.conversations.updated(source, state.conversations(source).copy(notice = "")).updated(target, saved)
      state.copy(
        active = if follow then target else state.active,
        pending = state.pending - source,
        conversations = conversations
      )
    }
    if follow then attach()
    if error.nonEmpty then notify(UiNotice(s"Turn failed in $target: $notice", "error"))
    else if !follow && target != source then notify(UiNotice(s"Regenerated in conversation $target.", "info"))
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
      case Success(TurnOutcome.Failed(PromptAcceptance.Accepted, Some(session), error))
          if session.id.value == id && state.now().generationEnabled =>
        finishSavedTurn(id, id, params.agentId, session.head, Some(error))
        return
      case Success(TurnOutcome.Failed(acceptance, _, error)) =>
        val notice = s"${error.message} (prompt: $acceptance). Reload and review saved history."
        notify(UiNotice(s"Turn failed: $notice", "error"))
        conversation.copy(
          draft = if acceptance == PromptAcceptance.NotAccepted then recoveryDraft else conversation.draft,
          reloadRequired = true,
          reviewRequired = true,
          resetContinuation = true,
          notice = notice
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
          draft = if state.now().generationEnabled then conversation.draft else recoveryDraft,
          reloadRequired = true,
          reviewRequired = true,
          resetContinuation = true,
          notice = unknownNotice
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
    state.update(s => s.copy(pending = s.pending - id, conversations = s.conversations.updated(id, updated)))
    // Admission explicitly ruled out a saved prompt. Refresh the broken path, not the rejected submission.
    result match {
      case Success(TurnOutcome.Failed(PromptAcceptance.NotAccepted, _, error))
          if error.code == "tool_exchange" && state.now().active == id =>
        reload()
      case _ => ()
    }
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
      case Success(TurnOutcome.Succeeded(session, answer)) =>
        completedReplies.emit(CompletedChatReply(id, answer.text, session.head.filter(_ => session.id.value == id)))
      case _ => ()
    }
    // Inventory is independently subscribed: terminal replies never refetch session lists or history.
  }
}
