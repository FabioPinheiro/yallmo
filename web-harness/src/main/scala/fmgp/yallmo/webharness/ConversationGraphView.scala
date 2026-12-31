package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{SessionId, SessionSummary}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.server.protocol.YallmoProtocol.{SessionState, SubscriptionScope}
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.util.{Failure, Success}
import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.util.control.NonFatal

/** The JS bridge owns its empty host; sidebar details and the retained reply footer have separate Laminar roots. */
private[webharness] object ConversationGraphView {
  @js.native
  private trait MessageNode extends js.Object {
    val id: String = js.native
    val parentId: String | Null = js.native
    val timestamp: String = js.native
    val role: String = js.native
    val author: String = js.native
    val confirmed: Boolean = js.native
  }

  @js.native
  private trait SessionNode extends js.Object {
    val id: String = js.native
    val head: String | Null = js.native
    val error: String | Null = js.native
    val title: String | Null = js.native
  }

  @js.native
  private trait GraphHandle extends js.Object {
    def update(messages: js.Array[MessageNode], sessions: js.Array[SessionNode]): Unit = js.native
    def setOwnAuthors(authors: js.Array[String]): Unit = js.native
    def navigateSession(id: String): Unit = js.native
    def navigateMessage(id: String): Unit = js.native
    def appendMessages(messages: js.Array[MessageNode], head: js.UndefOr[String]): Unit = js.native
    def destroy(): Unit = js.native
  }

  @js.native
  @JSGlobal("yallmoConversationGraph")
  private object Browser extends js.Object {
    def create(
        host: dom.Element,
        inspect: js.Function2[String, dom.Element, js.Function0[Unit]],
        selected: js.Function1[js.UndefOr[String], Unit],
        liveChanged: js.Function1[Boolean, Unit],
        messageSelected: js.Function1[js.UndefOr[String], Unit],
        inspectSession: js.Function2[String, dom.Element, js.Function0[Unit]],
        mountReply: js.Function1[dom.Element, js.Function0[Unit]],
        controlsHost: dom.Element,
        searchSelected: js.Function0[Unit]
    ): GraphHandle = js.native
  }

  /** Session navigation is an explicit selection even when its pointer is not available until bootstrap. */
  def navigateSession(branch: GraphBranchModel, id: String, navigate: String => Unit): Unit = {
    branch.select(None)
    navigate(id)
  }

  def apply(
      client: OrchestratorWSClient,
      speech: MessageSpeech,
      refreshes: Signal[Unit],
      navigation: EventStream[String],
      selected: Option[String] => Unit,
      branch: GraphBranchModel,
      chat: ChatModel,
      creations: GraphSessionCreateModel,
      agent: Signal[Option[AgentId]],
      connected: Signal[Boolean],
      updateSummaries: List[SessionSummary] => Unit,
      busy: Signal[Boolean],
      titles: ConversationTitleModel,
      archives: ConversationArchiveModel,
      heads: GraphSessionHeadModel,
      headUpdates: EventStream[SessionState],
      titleUpdates: EventStream[SessionState],
      editTitle: EventStream[Unit],
      ownAuthors: Signal[List[String]],
      getMessage: MessageId => Future[MessageSnapshot],
      controlsHost: dom.Element,
      searchSelected: () => Unit
  ): HtmlElement = {
    var ready = false
    var visible = !dom.document.hidden
    val model = new ConversationGraphModel(
      callback => client.subscribeEvents(callback, SubscriptionScope.All()),
      () => client.connectionVersion,
      () => ready,
      () => visible,
      updateSummaries
    )
    val visibilityChanged: js.Function1[dom.Event, Unit] = _ => {
      visible = !dom.document.hidden
      model.eligibilityChanged()
      chat.visibilityChanged(visible)
    }
    var graph = Option.empty[GraphHandle]
    var ownAuthorIds = js.Array[String]()
    val selectedSession = Var(Option.empty[String])
    def selectSession(id: Option[String]): Unit = {
      val changed = selectedSession.now() != id
      selectedSession.set(id)
      selected(id)
      if changed then
        id match {
          case Some(value) =>
            val previousAgent = chat.state.now().current.agent
            chat.resume(value)
            if chat.state.now().current.agent.isEmpty then
              previousAgent.foreach(agent => chat.selectAgent(AgentId.value(agent)))
            chat.enter(visible, refreshSessions = false)
          case None => chat.leave()
        }
    }
    val sessions = model.state.signal.map(_.snapshot.toList.flatMap(_.sessions))
    def sessionTarget(session: GraphSessionNode): ConversationTitleTarget =
      ConversationTitleTarget(
        SessionId.unsafe(session.id),
        session.info.flatMap(_.title),
        session.meta.fold(0L)(_.revision)
      )
    def navigateMessage(id: MessageId): Unit = graph.foreach(_.navigateMessage(MessageId.value(id)))
    var artifacts = Map.empty[String, MessageSnapshot]
    val bridgeError = Var(Option.empty[String])
    val messageInventory = model.state.signal
      .combineWith(branch.state.signal)
      .map { (state, branchState) =>
        (state.snapshot.toList.flatMap(_.messages) ++ branchState.messages).map(message => message.id -> message).toMap
      }
      .distinct
    val confirmedInventory = model.state.signal
      .combineWith(branch.state.signal)
      .map { (state, branchState) =>
        (state.snapshot.toList.flatMap(snapshot =>
          snapshot.messages.filter(m => snapshot.confirmedMessageIds(m.id))
        ) ++ branchState.messages)
          .map(message => message.id -> message)
          .toMap
      }
      .distinct
    def inspectSession(id: String, body: dom.Element): js.Function0[Unit] = {
      val session = model.state.signal.map(_.snapshot.flatMap(_.sessions.find(_.id == id)))
      val head = session.map(_.filter(_.error.isEmpty).flatMap(_.head).flatMap(MessageId.from(_).toOption)).distinct
      val selectedHead = chat.state.signal
        .combineWith(head, selectedSession.signal)
        .map { (s, graphHead, selected) =>
          selected.contains(id) && s.active == id && graphHead.nonEmpty &&
          s.current.snapshot.flatMap(_.messages.lastOption.map(_.id)) == graphHead
        }
        .distinct
      val available = selectedHead
        .combineWith(busy, heads.drafts.signal)
        .map { (selected, blocked, drafts) =>
          selected && !blocked && !drafts.values.exists(_.saving)
        }
        .distinct
      val recovery = new ToolRecoveryView(chat, getMessage, available)
      val root = render(
        body,
        div(
          child <-- selectedHead.map {
            case false => emptyNode
            case true  =>
              div(
                children <-- chat.state.signal
                  .combineWith(recovery.marked)
                  .map { (s, marked) =>
                    s.current.snapshot.toList.flatMap(_.messages).filter(m => marked(m.id))
                  }
                  .distinct
                  .map(_.map { message =>
                    App.messageCard(
                      message,
                      Val(message),
                      client,
                      speech,
                      getMessage = Some(getMessage),
                      conversation = Val(id),
                      beforeRead = recovery.controls(message)
                    )
                  }),
                recovery.continueAfterMove()
              )
          },
          GraphSessionInfoView(
            id,
            session,
            confirmedInventory,
            titles,
            heads,
            busy
              .combineWith(branch.state.signal, chat.state.signal)
              .map((busy, state, s) =>
                busy || state.pending.nonEmpty || s
                  .sessionBusy(id) || s.moving.nonEmpty || (s.active == id && s.toolRecovery.nonEmpty)
              ),
            navigateMessage,
            session => graph.foreach(_.navigateSession(session))
          ),
          child <-- head.combineWith(recovery.marked).map((id, marked) => id.filterNot(marked)).distinct.map {
            case None            => emptyNode
            case Some(messageId) =>
              div(
                cls := "graph-session-message-card",
                child <-- EventStream
                  .fromFuture(
                    getMessage(messageId)
                      .map(value =>
                        App.messageCard(
                          value,
                          Val(value),
                          client,
                          speech,
                          getMessage = Some(getMessage),
                          conversation = Val(id)
                        )
                      )
                      .recover { case NonFatal(error) => p(cls := "error", role := "alert", error.getMessage) }
                  )
                  .startWith(p(role := "status", "Loading message…"))
              )
          }
        )
      )
      () => root.unmount()
    }
    def inspect(id: String, host: dom.Element): js.Function0[Unit] = artifacts.get(id) match {
      case Some(message) =>
        val confirmed = model.isConfirmed(message.id) || branch.state.now().messages.exists(_.id == message.id)
        val content = Var[HtmlElement](
          if confirmed then p(role := "status", "Loading message…")
          else App.messageCard(message, Val(message), client, speech)
        )
        var active = true
        val root = render(
          host,
          div(
            GraphMessageInfoView(
              message,
              messageInventory,
              navigateMessage,
              sessions,
              id => navigateSession(branch, id, session => graph.foreach(_.navigateSession(session))),
              creations,
              busy.combineWith(branch.state.signal).map((busy, state) => busy || state.pending.nonEmpty),
              confirmedInventory.map(_.contains(message.id)),
              chat,
              model.state.signal
                .combineWith(branch.state.signal.map(_.messages).distinct, connected)
                .map {
                  case (_, messages, true) => model.generationActions(message.id, messages)
                  case _                   => Nil
                }
                .distinct,
              heads.drafts.signal
            ),
            div(child <-- content.signal)
          )
        )
        if confirmed then
          getMessage(message.id).onComplete {
            case Success(value) if active =>
              content.set(App.messageCard(value, Val(value), client, speech, getMessage = Some(getMessage)))
            case Failure(error) if active => content.set(p(cls := "error", role := "alert", error.getMessage))
            case _                        => ()
          }
        () => { active = false; root.unmount() }
      case None =>
        host.textContent = s"Message unavailable: $id"
        () => ()
    }
    def mergeBranches(): Unit = if model.state.now().displaySnapshot.nonEmpty && !model.state.now().loading then {
      val state = branch.state.now()
      artifacts ++= state.messages.map(message => MessageId.value(message.id) -> message)
      val adopt = if graph.nonEmpty then branch.consumeAdoptedHead() else None
      graph.foreach(
        _.appendMessages(
          js.Array(state.messages.map(message => messageNode(message, confirmed = true))*),
          adopt.fold[js.UndefOr[String]](js.undefined)(MessageId.value)
        )
      )
    }
    val host = div(
      cls := "graph-host",
      onMountCallback { context =>
        model.enable()
        try {
          graph = Some(
            Browser.create(
              context.thisNode.ref,
              (id, body) => inspect(id, body),
              id => selectSession(id.toOption),
              live => model.setLive(live),
              id =>
                branch.select(id.toOption.flatMap(value => MessageId.from(value).toOption).filter { messageId =>
                  model.isConfirmed(messageId) || branch.state.now().messages.exists(_.id == messageId)
                }),
              (id, body) => inspectSession(id, body),
              body => {
                val root = render(
                  body,
                  div(
                    child <-- selectedSession.signal.map(_.nonEmpty).distinct.map { session =>
                      if session then GraphSessionReplyView(chat, busy, archives)
                      else GraphBranchView(branch, agent, busy)
                    }
                  )
                )
                () => root.unmount()
              },
              controlsHost,
              () => searchSelected()
            )
          )
          graph.foreach(_.setOwnAuthors(ownAuthorIds))
          bridgeError.set(None)
          visible = !dom.document.hidden
          dom.document.addEventListener("visibilitychange", visibilityChanged)
          mergeBranches()
          model.eligibilityChanged()
        } catch {
          case NonFatal(error) => bridgeError.set(Some(s"Graph could not start: ${error.getMessage}"))
        }
      },
      onUnmountCallback { _ =>
        model.disable()
        dom.document.removeEventListener("visibilitychange", visibilityChanged)
        graph.foreach(_.destroy())
        graph = None
        selectSession(None)
        chat.leave()
        branch.select(None)
      },
      ownAuthors.distinct --> { authors =>
        ownAuthorIds = js.Array(authors*)
        graph.foreach(_.setOwnAuthors(ownAuthorIds))
      },
      // Eligibility owns the subscription; reconnect never replays authoring requests.
      connected.distinct --> { value => ready = value; model.eligibilityChanged() },
      branch.state.signal.map(_.messages).distinct --> (_ => mergeBranches()),
      branch.state.signal.map(_.reviewRequired).distinct.changes.filter(identity) --> (_ => model.refresh()),
      titleUpdates --> model.acceptTitleInfo,
      headUpdates --> { snapshot =>
        model.acceptSessionHead(snapshot)
        if selectedSession.now().contains(snapshot.id.value) && !chat.state.now().sessionBusy(snapshot.id.value)
        then chat.reload()
      },
      creations.created.events --> model.acceptCreatedSession,
      chat.sessionSnapshots.events --> { case (snapshot, revision) => model.acceptSessionSnapshot(snapshot, revision) },
      editTitle --> { _ =>
        selectedSession.now().foreach { id =>
          graph.foreach(_.navigateSession(id))
          model.state
            .now()
            .snapshot
            .flatMap(_.sessions.find(_.id == id))
            .filter(_.error.isEmpty)
            .foreach(session => titles.begin(sessionTarget(session)))
        }
      },
      navigation --> (id => navigateSession(branch, id, session => graph.foreach(_.navigateSession(session)))),
      refreshes.changes --> (_ => model.refresh()),
      // Do not allocate/focus a partial graph while paginated bootstrap is still bringing in ancestors.
      // A refresh retains the last rendered graph until the new baseline is complete.
      model.state.signal.map(_.displaySnapshot).distinct --> { snapshot =>
        snapshot.foreach { value =>
          val messages = (value.messages ++ branch.state.now().messages).distinctBy(_.id)
          artifacts = messages.map(message => MessageId.value(message.id) -> message).toMap
          graph.foreach(
            _.update(
              js.Array(
                messages.map(message =>
                  messageNode(
                    message,
                    value.confirmedMessageIds
                      .contains(message.id) || branch.state.now().messages.exists(_.id == message.id)
                  )
                )*
              ),
              js.Array(value.sessions.map(sessionNode)*)
            )
          )
          mergeBranches()
        }
      }
    )
    sectionTag(
      cls := "conversation-layout graph-page",
      child <-- model.state.signal.map(_.error).combineWith(bridgeError.signal).map { case (loadError, startupError) =>
        loadError.orElse(startupError).fold[HtmlElement](span())(message => p(cls := "error", role := "alert", message))
      },
      host
    )
  }

  private def messageNode(message: MessageSnapshot, confirmed: Boolean): MessageNode =
    js.Dynamic
      .literal(
        id = MessageId.value(message.id),
        parentId = message.parentId.fold[String | Null](null)(MessageId.value),
        timestamp = message.timestamp.toString,
        role = message.role,
        author = AgentId.value(message.agentId),
        confirmed = confirmed
      )
      .asInstanceOf[MessageNode]

  private def sessionNode(session: GraphSessionNode): SessionNode =
    js.Dynamic
      .literal(
        id = session.id,
        head = session.head.orNull,
        error = session.error.orNull,
        title = session.info.flatMap(_.title).orNull
      )
      .asInstanceOf[SessionNode]
}
