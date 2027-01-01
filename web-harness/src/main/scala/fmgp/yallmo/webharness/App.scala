package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.clientharness.ControlAction
import fmgp.yallmo.model.{AgentId, BlobId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.{MessageSnapshot, MessagesPage, SessionState}
import org.scalajs.dom
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

object App {
  private enum LoadState[+A] {
    case Loading
    case Ready(value: A)
    case Failed(message: String)
  }

  def main(args: Array[String]): Unit = {
    val _ = args
    renderOnDomContentLoaded(dom.document.getElementById("app"), LoginView(application))
  }

  private def load[A](request: => Future[A]): Signal[LoadState[A]] =
    EventStream
      .fromFuture(
        request.map(value => LoadState.Ready(value): LoadState[A]).recover { case NonFatal(error) =>
          LoadState.Failed(Option(error.getMessage).getOrElse("Request failed"))
        }
      )
      .startWith(LoadState.Loading)

  private def runRepository[A](effect: zio.Task[A]): Future[A] = zio.Unsafe.unsafe { (unsafe: zio.Unsafe) ?=>
    zio.Runtime.default.unsafe.runToFuture(effect)
  }

  private def application(username: String, logout: () => Unit, checkSession: () => Unit): HtmlElement = {
    val notifications = new UiNotifications
    val speech = new MessageSpeech(
      MessageSpeech.browserPlayback,
      notifications.publish,
      initialAutoRead = MessageSpeech.browserAutoRead,
      saveAutoRead = MessageSpeech.saveBrowserAutoRead
    )
    val disconnected = new EventBus[Throwable]
    val client = new OrchestratorWSClient(OrchestratorWSClient.defaultEndpoint, onDisconnect = disconnected.emit)
    var repositoryClosed = false
    var repositoryStarted = false
    val messageRepository = {
      repositoryStarted = true
      runRepository(for {
        owner <- zio.Scope.make
        repository <- owner
          .extend(MessageRepository.make(new RpcMessageSource(client)))
          .onError(_ => owner.close(zio.Exit.unit))
      } yield (owner, repository))
    }
    def getMessage(id: MessageId): Future[MessageSnapshot] = {
      val version = client.connectionVersion
      messageRepository
        .flatMap { case (_, repository) =>
          if repositoryClosed then Future.failed(new IllegalStateException("Application closed"))
          else runRepository(repository.get(id).mapError(error => new RuntimeException(error.toString)))
        }
        .map { message =>
          if repositoryClosed || version != client.connectionVersion then
            throw new IllegalStateException("Message lookup context changed")
          message
        }
    }
    def loadPage(version: Long, params: MessagesPage.Params, active: () => Boolean): Future[MessagesPage.Result] =
      for {
        page <- client.messagePage(params, () => !active())
        _ <- messageRepository.flatMap { case (_, repository) =>
          if !active() then Future.successful(())
          else
            runRepository(
              repository.rememberPage(version, page.messages, active).mapError(error => new RuntimeException(error.toString))
            )
        }
      } yield page

    val providers = new ProvidersModel(
      () => client.providers(),
      client.startProviderLogin,
      client.completeProviderLogin,
      client.cancelProviderLogin
    )
    val skills = new SkillsModel(client.skills, client.skill, client.skillAvailability, client.agentSkills)
    val compactView = Var(true)
    val chat = new ChatModel(client, notifications.publish)
    val titleUpdates = new EventBus[SessionState]
    val titles = new ConversationTitleModel(
      client,
      snapshot => {
        chat.acceptTitleInfo(snapshot)
        titleUpdates.emit(snapshot)
      },
      notifications.publish
    )
    val archives = new ConversationArchiveModel(
      client.setSessionArchived,
      client.sessionState,
      () => client.connectionVersion,
      snapshot => {
        chat.acceptTitleInfo(snapshot)
        titleUpdates.emit(snapshot)
      },
      notifications.publish
    )
    val selectedAgent = chat.state.signal.map(_.current.agent).distinct
    val scalamode =
      new ScalamodeModel(client.invokeAgent, () => chat.state.now().current.agent, () => client.scalamodeCapabilities())
    val branch = new GraphBranchModel(
      client.submitBranch,
      () => chat.state.now().current.agent,
      () => chat.state.now().voiceBusy || scalamode.state.now().pending,
      () => client.connectionVersion
    )
    val branchBusy = branch.state.signal.map(_.pending.nonEmpty).distinct
    val headUpdates = new EventBus[SessionState]
    val heads = new GraphSessionHeadModel(
      client.moveSessionHead,
      client.sessionState,
      () => client.connectionVersion,
      () =>
        chat.state.now().voiceBusy || scalamode.state
          .now()
          .pending || branch.state.now().pending.nonEmpty,
      headUpdates.emit,
      sessionBusy = id => chat.state.now().sessionBusy(id.value)
    )
    val sessionCreations = new GraphSessionCreateModel(
      client.createSession,
      () => client.connectionVersion,
      () =>
        chat.state.now().voiceBusy ||
          scalamode.state
            .now()
            .pending || branch.state.now().pending.nonEmpty || heads.drafts.now().values.exists(_.saving)
    )
    val voice = new VoiceModel(
      chat,
      VoiceRecorder.browser,
      VoiceTransfer.browser(client),
      notifications.publish,
      () => speech.stop()
    )
    val liveVoice = new LiveVoiceModel(
      chat,
      LiveVoiceRecorder.browser,
      new LiveAudioClient(client),
      () => speech.stop(),
      notifications.publish
    )
    val liveDictationStarts = new EventBus[Unit]
    val dictationStarts = new EventBus[Unit]
    val connection = Var("Connecting…")
    val connecting = Var(false)
    val connected = Var(false)
    val ownAuthors = Var(List.empty[String])
    val sidebarOpen = Var(false)
    val topHidden = Var(false)
    val settingsOpen = Var(false)
    val route = Var(ViewRoute.parse(dom.window.location.hash))
    val toolbarTitle = route.signal
      .combineWith(chat.state.signal)
      .map((view, state) => if view == ViewRoute.Chat then state.conversationName else view.title)
      .distinct
    val settings = new SettingsDrawer(settingsOpen, () => sidebarOpen.set(false))
    val liveControls = new LiveVoiceControls(
      chat,
      liveVoice,
      () => liveDictationStarts.emit(()),
      route.signal.map(_ == ViewRoute.Chat)
    )
    val refresh = new EventBus[Unit]
    val refreshes = refresh.events.startWith(())
    var intentionalClose = false
    var mounted = false
    lazy val restart: ServerRestartModel = new ServerRestartModel(
      () => client.restartServer(),
      () => ServerRestartModel.readyForLogin(),
      () => {
        recovery.stop()
        speech.disconnect()
        voice.disable()
        liveVoice.disable()
        chat.disable()
        titles.disable()
        archives.disable()
        heads.disable()
        sessionCreations.disable()
        providers.disable()
        scalamode.disable()
        branch.disable()
        // Opening the native modal dismisses the phone's settings popover. Reopen it after close for progress.
        val _ = dom.window.requestAnimationFrame(_ => if mounted && restart.restarting then settings.show())
      },
      () => recovery.reconnect(),
      () => dom.window.location.reload()
    )
    lazy val restartView = new ServerRestartView(restart)
    lazy val recovery: ConnectionRecovery = new ConnectionRecovery(
      () =>
        messageRepository.flatMap { _ =>
          if repositoryClosed then Future.failed(new IllegalStateException("Application closed")) else client.connect()
        },
      () => { connecting.set(true); connection.set("Connecting…") },
      info => {
        connecting.set(false)
        val view = route.now()
        restart.configure(info)
        ownAuthors.set(info.identity.agentIds.toList.map(AgentId.value))
        chat.configure(info, refreshSessions = view != ViewRoute.Graph && view != ViewRoute.GraphExplorer)
        titles.configure(info)
        archives.configure(info)
        heads.configure(info)
        sessionCreations.configure(info)
        scalamode.configure(info)
        branch.configure(info)
        speech.configure(client, info)
        voice.configure(info)
        liveVoice.configure(info)
        providers.configure(info)
        // Explorer loads on the transition below, or on this refresh if reconnect reused the open socket.
        refresh.emit(())
        connected.set(true)
        connection.set(if OrchestratorWSClient.canChat(info) then "" else "Read only")
      },
      (_, attempt, delay) => {
        connecting.set(false)
        connection.set(f"Disconnected. Reconnecting in ${delay / 1000.0}%.1fs ($attempt/5)…")
      },
      error => {
        connecting.set(false)
        connected.set(false)
        connection.set(s"Disconnected: ${error.getMessage}. Use Reconnect to try again.")
        checkSession()
      },
      notify = notifications.publish
    )
    def disposeRepository(): Unit = if !repositoryClosed then {
      repositoryClosed = true
      if repositoryStarted then
        messageRepository.foreach { case (owner, _) =>
          val _ = runRepository(owner.close(zio.Exit.unit))
        }
    }
    def close(): Unit = {
      restart.stop()
      recovery.stop()
      connected.set(false)
      speech.disconnect()
      titles.disable()
      archives.disable()
      heads.disable()
      sessionCreations.disable()
      chat.disable()
      voice.disable()
      liveVoice.disable()
      providers.disable()
      skills.suspend(clear = true)
      scalamode.disable()
      branch.disable()
      intentionalClose = true
      client.close()
      intentionalClose = false
    }
    def connect(): Unit = {
      if !connecting.now() && chat.state.now().pending.values.forall(_.recovering) && !chat.state.now().voiceBusy &&
        !scalamode.state.now().pending && branch.state.now().pending.isEmpty && !providers.state.now().busy
      then if !restart.restarting then recovery.reconnect()
    }
    def openChat(): Unit = {
      route.set(ViewRoute.Chat)
      dom.window.location.hash = ViewRoute.Chat.href
      sidebarOpen.set(false)
    }
    // The bridge owns only this empty slot; routed controls never move an existing managed node.
    val graphControls = div()
    val graphSession = Var(Option.empty[String])
    val graphNavigation = new EventBus[String]
    val graphTitleEditing = new EventBus[Unit]
    val sessionNavigation = new SidebarSessionNavigation(
      () => route.now(),
      chat.resume,
      () => openChat(),
      id => { graphSession.set(Some(id)); graphNavigation.emit(id) },
      () => sidebarOpen.set(false)
    )
    val sidebarSession = route.signal.combineWith(chat.state.signal.map(_.active), graphSession.signal).map {
      case (ViewRoute.Graph, _, selected) => selected
      case (_, active, _)                 => Option.when(active.nonEmpty)(active)
    }
    val chatSidebar = ChatView.sidebar(chat, () => openChat(), sidebarSession, sessionNavigation.select)
    val explorerSessions = new GraphExplorerSessions(() => sidebarOpen.set(false))
    val explorerSidebar = explorerSessions.view()
    def unavailable(): Unit =
      notifications.publish(UiNotice("This control is not available right now.", "warn"))
    def focus(selector: String): Unit = if !WebKeyboard.focus(selector) then unavailable()
    def activate(selector: String): Unit = if !WebKeyboard.activate(selector) then unavailable()
    def focusChat(selector: String): Unit = {
      openChat()
      // Hash routing mounts the composer before focus is applied; never steal focus after leaving Chat.
      val _ = dom.window.requestAnimationFrame { _ =>
        if mounted && ViewRoute.parse(dom.window.location.hash) == ViewRoute.Chat then focus(selector)
      }
    }
    val keyboard = new WebKeyboard(
      ViewRoute.tabs.map { tab =>
        WebCommand(
          tab.command,
          () => {
            dom.window.location.hash = tab.href
            sidebarOpen.set(false)
          }
        )
      } ++ List(
        WebCommand(
          ControlAction.Edit,
          () =>
            route.now() match {
              case ViewRoute.Scalamode => focus("#scalamode-code")
              case ViewRoute.Graph     => focus("#graph-composer")
              case _                   => focusChat("#chat-composer")
            }
        ),
        WebCommand(
          ControlAction.Agents,
          () => settings.reveal("#configured-agent")
        ),
        WebCommand(
          ControlAction.Conversations,
          () => {
            sidebarOpen.set(true)
            val _ = dom.window.requestAnimationFrame(_ => focus(".conversation-list button"))
          }
        ),
        WebCommand(
          ControlAction.NewConversation,
          () => {
            sidebarOpen.set(true)
            val _ = dom.window.requestAnimationFrame(_ => activate("#new-conversation"))
          }
        ),
        WebCommand(
          ControlAction.Reload,
          () => {
            if route.now() == ViewRoute.Chat then activate("#reload-history") else refresh.emit(())
          }
        ),
        WebCommand(
          ControlAction.RenameConversation,
          () => {
            if route.now() == ViewRoute.Graph then {
              if graphSession.now().nonEmpty && titles.enabled.now() then graphTitleEditing.emit(())
              else unavailable()
            } else {
              openChat()
              val _ = dom.window.requestAnimationFrame { _ =>
                if mounted && ViewRoute.parse(dom.window.location.hash) == ViewRoute.Chat then
                  settings.show()
                  val _ = dom.window.requestAnimationFrame { _ =>
                    if mounted && route.now() == ViewRoute.Chat then
                      if chat.state.now().current.snapshot.exists(s => titles.drafts.now().contains(s.id)) then
                        focus("#conversation-title-input")
                      else activate("#rename-conversation")
                  }
              }
            }
          }
        ),
        WebCommand(ControlAction.ReloadConversations, () => chat.refresh()),
        WebCommand(ControlAction.Username, () => settings.reveal("#username")),
        WebCommand(ControlAction.Reconnect, () => connect()),
        WebCommand(ControlAction.Dictation, () => focusChat(".voice-record")),
        WebCommand(ControlAction.StopSpeech, () => speech.stop()),
        WebCommand(ControlAction.Content, () => focus("#content"))
      ),
      () => { sidebarOpen.set(false); settings.close() },
      voice,
      () => settings.close()
    )
    div(
      cls := "app",
      keyboard.view(),
      restartView.confirmation,
      SessionCreateDialog(sessionCreations, () => settings.close()),
      route.signal.distinct.changes --> (_ => sessionCreations.cancel()),
      route.signal.map(_ != ViewRoute.GraphExplorer).distinct --> chat.setActivityEnabled,
      sessionCreations.created.events --> { snapshot =>
        chat.acceptTitleInfo(snapshot)
        notifications.publish(UiNotice("Session created. Open it from the conversation list."))
      },
      sidebarOpen.signal.changes --> (expanded => if expanded then settings.close()),
      branchBusy --> scalamode.setBranchBusy,
      voice.state.signal
        .combineWith(liveVoice.state.signal)
        .map { (batch, live) =>
          batch.phase == VoicePhase.Preparing || batch.phase == VoicePhase.Recording || batch.phase == VoicePhase.Stopping || live.busy
        }
        .distinct --> speech.setCaptureActive,
      disconnected.events --> { error =>
        if mounted && !intentionalClose then {
          connected.set(false)
          restart.disconnected()
          speech.disconnect()
          voice.disable()
          liveVoice.disable()
          chat.disable()
          titles.disable()
          archives.disable()
          heads.disable()
          sessionCreations.disable()
          providers.disable()
          skills.suspend(clear = true)
          scalamode.disable()
          branch.disable()
          connection.set(s"Disconnected: ${error.getMessage}")
          if !restart.restarting then {
            checkSession()
            recovery.disconnected(error)
          }
        }
      },
      onMountCallback { _ => mounted = true; connect() },
      onUnmountCallback { _ => mounted = false; speech.stop(); close(); disposeRepository() },
      windowEvents(_.onBeforeUnload) --> (_ => { speech.stop(); close(); disposeRepository() }),
      windowEvents(_.onPageHide) --> (_ => { speech.stop(); voice.cancel(false); liveVoice.cancel() }),
      windowEvents(_.onHashChange).map(_ => ViewRoute.parse(dom.window.location.hash)) --> route.writer,
      button(
        cls := "skip-link",
        typ := "button",
        "Skip to content",
        onClick --> (_ => dom.document.getElementById("content").asInstanceOf[dom.HTMLElement].focus())
      ),
      settings.view(
        Seq(
          sectionTag(
            cls := "settings-section",
            h2("Agent"),
            label(
              "Chat agent",
              ChatView.agentSelect(chat)
            )
          ),
          speech.controls(),
          liveControls.view(),
          div(
            cls := "debug-dictation",
            hidden <-- UiSettings.DEBUG.signal.combineWith(route.signal).map { (debug, view) =>
              !debug || view != ViewRoute.Chat
            },
            ChatView.voiceControls(chat, voice, () => dictationStarts.emit(()))
          ),
          sectionTag(
            cls := "settings-section",
            button(
              typ := "button",
              idAttr := "compact-view",
              cls := "compact-view",
              "Compact view",
              aria.pressed <-- compactView.signal.map(_.toString),
              onClick --> (_ => compactView.update(!_))
            )
          ),
          sectionTag(
            cls := "settings-section settings-actions",
            span(
              cls := "connection-status",
              role := "status",
              child.text <-- connection.signal
                .combineWith(connected.signal)
                .map((message, online) =>
                  if message.nonEmpty then message else if online then "● Connected" else "Disconnected"
                )
            ),
            button(
              typ := "button",
              "Reconnect",
              idAttr := "reconnect",
              disabled <-- connecting.signal
                .combineWith(
                  chat.state.signal,
                  scalamode.state.signal,
                  providers.state.signal,
                  branchBusy,
                  restart.phase.signal.map(_.restarting)
                )
                .map { case (busy, state, scalaState, providerState, branchPending, restartPending) =>
                  restartPending || busy || state.pending.values.exists(
                    !_.recovering
                  ) || state.voiceBusy || scalaState.pending || providerState.busy || branchPending
                },
              onClick --> (_ => connect())
            ),
            restartView.controls,
            button(
              typ := "button",
              cls := "debug-toggle",
              "DEBUG",
              aria.pressed <-- UiSettings.DEBUG.signal.map(_.toString),
              onClick --> (_ => UiSettings.DEBUG.update(!_))
            ),
            keyboard.helpButton()
          ),
          sectionTag(
            cls := "settings-section",
            h2("Account ", span(cls := "username", idAttr := "username", tabIndex := 0, username)),
            button(typ := "button", "Log out", onClick --> (_ => { close(); logout() }))
          )
        ),
        pageTitle = route.signal.map {
          case ViewRoute.Chat  => Some("Session:")
          case ViewRoute.Graph => Some("Graph")
          case _               => None
        },
        pageControls = div(
          cls := "settings-page-controls",
          child <-- route.signal.distinct.map {
            case ViewRoute.Chat  => ChatView.controls(chat, titles, archives, sessionCreations)
            case ViewRoute.Graph => graphControls
            case _               => emptyNode
          }
        )
      ),
      ApplicationSidebar(
        sidebarOpen,
        div(
          cls := "sidebar-navigation",
          navTag(
            cls := "tabs",
            aria.label := "Views",
            ViewRoute.tabs.map { tab =>
              a(
                href := tab.href,
                tab.title,
                cls <-- route.signal.map(current => if current.title == tab.title then "tab selected" else "tab"),
                aria.current <-- route.signal.map(current => if current.title == tab.title then "page" else "false"),
                onClick --> (_ => sidebarOpen.set(false))
              )
            }
          ),
          child <-- route.signal.map(_ == ViewRoute.GraphExplorer).distinct.map {
            if _ then explorerSidebar else chatSidebar
          }
        ),
        topHidden.set
      ),
      div(
        cls := "main-column",
        div(
          cls <-- route.signal.map(view => if view == ViewRoute.Graph then "toolbar toolbar-graph" else "toolbar"),
          span(
            cls := "toolbar-context",
            title <-- toolbarTitle,
            span(cls := "toolbar-caption", child.text <-- toolbarTitle)
          ),
          div(
            cls := "chat-toolbar-controls",
            FloatingToolbarControl("floating-live", liveControls.quick(), topHidden.signal, liveControls.available),
            FloatingToolbarControl("floating-settings", settings.trigger(), topHidden.signal)
          )
        ),
        div(
          cls := "content-area",
          notifications.view(),
          mainTag(
            idAttr := "content",
            tabIndex := -1,
            child <-- route.signal.distinct.map {
              case ViewRoute.Chat =>
                ChatView(
                  chat,
                  client,
                  speech,
                  voice,
                  liveVoice,
                  liveDictationStarts.events,
                  dictationStarts.events,
                  getMessage,
                  compactView.signal
                )
              case ViewRoute.Wasm =>
                WasmAppsView(
                  client,
                  connected.signal,
                  () => chat.state.now().current.snapshot.toSeq.flatMap(_.messages),
                  getMessage
                )
              case ViewRoute.Scalamode => ScalamodeView(scalamode, selectedAgent)
              case ViewRoute.Providers => ProvidersView(providers, refreshes)
              case ViewRoute.Skills    =>
                SkillsView(skills, chat.state.signal.map(_.agents.map(AgentId.value).toList), refreshes)
              case ViewRoute.Sdlc  => SdlcView(refreshes)
              case ViewRoute.Graph =>
                ConversationGraphView(
                  client,
                  speech,
                  refreshes,
                  graphNavigation.events,
                  graphSession.set,
                  branch,
                  chat,
                  sessionCreations,
                  selectedAgent,
                  connected.signal,
                  chat.updateSummaries,
                  chat.state.signal
                    .map(_.voiceBusy)
                    .combineWith(scalamode.state.signal.map(_.pending))
                    .map(_ || _),
                  titles,
                  archives,
                  heads,
                  headUpdates.events,
                  titleUpdates.events,
                  graphTitleEditing.events,
                  ownAuthors.signal,
                  getMessage,
                  graphControls.ref,
                  () => settings.close()
                )
              case ViewRoute.GraphExplorer =>
                GraphExplorerView(
                  connected.signal,
                  refresh.events,
                  () => Option.when(
                    connected.now() && !repositoryClosed && route.now() == ViewRoute.GraphExplorer &&
                      ViewRoute.parse(dom.window.location.hash) == ViewRoute.GraphExplorer
                  )(client.connectionVersion),
                  client,
                  loadPage,
                  getMessage,
                  explorerSessions,
                  notifications.publish
                )
              case ViewRoute.Agents =>
                listPage(
                  "Agents",
                  "No registered agents. This lists the runtime registry, not historical message authors.",
                  () => client.agents(),
                  refreshes
                ) { ids =>
                  div(
                    p(
                      cls := "muted",
                      "Use Inspect: Tools, Skills or Instructions to view a configured agent’s effective capabilities and full prompt. Select an inspected skill name to read its details. Inspection does not run inference or execute tools."
                    ),
                    ul(
                      cls := "agent-tools-list",
                      children <-- ids.split(identity) { (id, _, _) =>
                        AgentToolsView(
                          id,
                          chat.state.signal.map(_.agents.contains(AgentId(id))).distinct,
                          client.tools,
                          client.agentSkills,
                          client.agentInstructions
                        )
                      }
                    )
                  )
                }
              case ViewRoute.Blobs =>
                listPage("Blobs", "No stored blobs.", () => client.blobs(), refreshes) { ids =>
                  div(
                    p(cls := "muted", "Stored files. Download a blob to save it to your device."),
                    ul(
                      cls := "blob-list",
                      aria.label := "Stored blobs",
                      children <-- ids.split(identity) { (id, _, _) =>
                        li(
                          cls := "blob-row",
                          div(
                            cls := "blob-identity",
                            span(cls := "muted", "Blob ID"),
                            code(id.value)
                          ),
                          downloadButton(id, "Download", client)
                        )
                      }
                    )
                  )
                }
            }
          )
        )
      )
    )
  }

  private def listPage[A](
      title: String,
      empty: String,
      fetch: () => Future[List[A]],
      refreshes: Signal[Unit]
  )(render: Signal[List[A]] => HtmlElement): HtmlElement = {
    val state = refreshes.flatMapSwitch(_ => load(fetch()))
    sectionTag(
      cls := "page",
      h2(title),
      status(state),
      p(
        cls := "muted",
        child.text <-- state.map {
          case LoadState.Ready(Nil) => empty
          case _                    => ""
        }
      ),
      render(values(state))
    )
  }

  private def values[A](state: Signal[LoadState[List[A]]]): Signal[List[A]] =
    state.map {
      case LoadState.Ready(items) => items
      case _                      => Nil
    }

  private def status[A](state: Signal[LoadState[A]]): HtmlElement =
    div(
      aria.live := "polite",
      child <-- state.map {
        case LoadState.Loading         => p(cls := "muted", role := "status", "Loading…")
        case LoadState.Failed(message) => p(cls := "error", role := "alert", message)
        case _                         => emptyNode
      }
    )

  private[webharness] def messageCard(
      initial: MessageSnapshot,
      updates: Signal[MessageSnapshot],
      client: OrchestratorWSClient,
      speech: MessageSpeech,
      pending: Signal[Boolean] = Val(false),
      getMessage: Option[MessageId => Future[MessageSnapshot]] = None,
      conversation: Signal[String] = Val(""),
      beforeRead: Modifier[HtmlElement] = emptyMod,
      knownMessages: () => Map[MessageId, MessageSnapshot] = () => Map.empty
  ): HtmlElement = {
    val loaded = Var(Option.empty[MessageSnapshot])
    val message = updates.combineWith(loaded.signal).map { (header, full) => full.getOrElse(header) }
    val readable =
      message.map(value => FileEditedView.summary(value).fold(value)(text => value.copy(content = Some(text))))
    val readAloud = speech.forCard(readable, pending, conversation)
    val collapsed = Var(
      FileEditedView.positions(initial).isEmpty &&
        ((initial.role != "assistant" && initial.role != "user" && initial.content.isEmpty) ||
          MessageText.startsCollapsed(initial.role, initial.content.getOrElse("")))
    )
    val raw = Var(false)
    val loadError = Var(Option.empty[String])
    var active = false
    var loading = false
    var isPending = false
    def load(): Unit = if active && !loading && !isPending && loaded.now().isEmpty then
      getMessage.foreach { fetch =>
        loading = true
        loadError.set(None)
        fetch(initial.id).onComplete {
          case Success(value) if active => loading = false; loaded.set(Some(value))
          case Failure(error) if active => loading = false; loadError.set(Some(error.getMessage))
          case _                        => ()
        }
      }
    articleTag(
      onMountCallback(_ => active = true),
      onUnmountCallback(_ => active = false),
      collapsed.signal.combineWith(pending, message).distinct --> { (closed, provisional, value) =>
        isPending = provisional
        if !closed && value.content.isEmpty && FileEditedView.positions(value).isEmpty then load()
      },
      cls <-- message.map(value =>
        value.role match {
          case "user"      => "message message-user"
          case "assistant" => "message message-assistant"
          case _           => "message"
        }
      ),
      div(
        cls := "message-meta",
        MessageBodyView.toggle(
          collapsed,
          span(cls := "role", child.text <-- message.map(_.role)),
          strong(child.text <-- message.map(value => AgentId.value(value.agentId))),
          span(child.text <-- message.map(_.toolName.fold("")(_.value)))
        ),
        timeTag(
          title := "UTC",
          child.text <-- message.map(value => MessageText.formatTimestamp(value.timestamp))
        ),
        span(role := "status", hidden <-- pending.map(!_), "Pending publication"),
        beforeRead,
        button(
          typ := "button",
          cls := "message-raw-toggle",
          "Raw",
          title := "Show original message text",
          aria.pressed <-- raw.signal.map(_.toString),
          onClick --> { _ =>
            raw.update(!_)
            collapsed.set(false)
          }
        ),
        readAloud.button
      ),
      child <-- message
        .combineWith(pending)
        .map((snapshot, provisional) => WasmAppsModel.confirmedBuild(snapshot, provisional))
        .distinct
        .map(_.fold[HtmlElement](span())(WasmAppsView.card)),
      div(
        cls := "message-body",
        hidden <-- collapsed.signal,
        div(
          cls := "message-debug-identity",
          hidden <-- UiSettings.DEBUG.signal.map(!_),
          code(child.text <-- message.map(value => s"Message ID: ${MessageId.value(value.id)}")),
          code(child.text <-- message.map(value => s"Parent: ${value.parentId.fold("(root)")(MessageId.value)}"))
        ),
        child <-- message.map(_.inference).distinct.combineWith(UiSettings.DEBUG.signal).map {
          case (Some(inference), true) => MessageInferenceView(inference)
          case _                       => emptyNode
        },
        child <-- message
          .combineWith(pending, loadError.signal, raw.signal)
          // A keyed card can still receive unchanged headers/pending flags on append.
          // Keep its body (and asynchronous diagrams) mounted until rendered input changes.
          .distinctBy { (value, provisional, error, raw) =>
            (
              value.role,
              value.toolName,
              value.content,
              value.executionEnvironment,
              value.appliedEdits,
              raw,
              Option.when(value.content.isEmpty || value.appliedEdits.nonEmpty)(provisional -> error)
            )
          }
          .map { (value, provisional, error, raw) =>
            FileEditedView.summary(value) match {
              case Some(summary) =>
                if raw then MessageBodyView.raw(summary)
                else FileEditedView(value, summary, knownMessages, getMessage.filterNot(_ => provisional))
              case None if value.content.nonEmpty =>
                val body = if raw then MessageBodyView.raw(value.content.getOrElse("")) else messageBody(value)
                MarkdownView.withSpeechHighlight(body, readAloud.current)
              case None if provisional || getMessage.isEmpty =>
                p(role := "status", "Content not delivered; pending publication.")
              case None =>
                error.fold[HtmlElement](p(role := "status", "Loading message…"))(reason =>
                  div(
                    p(cls := "error", role := "alert", reason),
                    button(typ := "button", "Retry content", onClick --> (_ => load()))
                  )
                )
            }
          },
        div(
          cls := "attachments",
          children <-- message.map(_.blobIds.toList).split(identity) { (id, _, _) =>
            downloadButton(id, s"Download attachment ${id.value}", client)
          }
        )
      )
    )
  }

  private def downloadButton(id: BlobId, label: String, client: OrchestratorWSClient): HtmlElement = {
    val busy = Var(false)
    val error = Var("")
    div(
      cls := "download-control",
      button(
        typ := "button",
        cls := "blob-download",
        aria.label <-- busy.signal.map(if _ then s"Downloading blob ${id.value}" else s"Download blob ${id.value}"),
        disabled <-- busy.signal,
        child.text <-- busy.signal.map(if _ then "Downloading…" else label),
        onClick --> { _ =>
          if !busy.now() then {
            busy.set(true)
            error.set("")
            client.download(id).onComplete { result =>
              busy.set(false)
              result.failed.foreach(cause => error.set(Option(cause.getMessage).getOrElse("Download failed")))
            }
          }
        }
      ),
      span(
        cls := "muted download-status",
        role := "status",
        child.text <-- busy.signal.map(if _ then "Preparing your download…" else "")
      ),
      child <-- error.signal.map { message =>
        if message.nonEmpty then p(cls := "error download-error", role := "alert", message)
        else emptyNode
      }
    )
  }

  private def messageBody(message: MessageSnapshot): HtmlElement =
    div(
      message.executionEnvironment.fold[HtmlElement](span())(environment =>
        p(cls := "muted", s"Scala execution environment: ${environment.wire}")
      ),
      messageContent(message)
    )

  private def messageContent(message: MessageSnapshot): HtmlElement =
    ToolCallContent.scalaSource(message.role, message.toolName, message.content.getOrElse("")) match {
      case Some(source) =>
        div(
          cls := "scalamode-tool-call",
          div(
            cls := "source-file",
            MarkdownView.scalaCode(source)
          )
        )
      case None =>
        ToolCallContent.bashCommand(message.role, message.toolName, message.content.getOrElse("")) match {
          case Some(command) =>
            div(
              cls := "bash-tool-call",
              div(
                cls := "source-file terminal-command",
                div(
                  cls := "terminal-command-body",
                  span(cls := "terminal-prompt", aria.hidden := true, "$"),
                  pre(code(command))
                )
              )
            )
          case None => genericMessageBody(message)
        }
    }

  private def genericMessageBody(message: MessageSnapshot): HtmlElement =
    (if message.role == "tool_result" then ToolResultContent.parse(message.content.getOrElse("")) else None) match {
      case Some(result) =>
        div(
          cls := "tool-result",
          dl(
            cls := "result-fields",
            result.metadata.map { field =>
              div(cls := "result-field", dt(field.name), dd(field.text))
            }
          ),
          result.blocks.map { field =>
            div(
              cls := "result-block",
              strong(cls := "result-label", field.name),
              MessageBodyView(field.text, markdown = false)
            )
          }
        )
      case None =>
        MessageBodyView(
          MessageText.format(message.role, message.content.getOrElse("")),
          markdown = message.role != "tool_call" && message.role != "tool_result"
        )
    }

}
