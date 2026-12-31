package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.keys.{EventProp, HtmlAttr}
import fmgp.yallmo.clientharness.{KeyInput, KeyboardControls}
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.{MessageSnapshot, TurnGenerate}
import fmgp.yallmo.orchestration.SessionId
import org.scalajs.dom
import scala.scalajs.js

/** Laminar chat components placed in the application shell by [[App]].
  *
  * Desktop layout: [[App]] owns the three-column shell, top toolbar, settings panel and notifications.
  * {{{
  * +------------------------+------------------------------------+----------------------------------+
  * | Application sidebar    |       <session name>  / quick mic  | Session:                         |
  * | YALLMO / view links    |------------------------------------| Session name                     |
  * |                        | apply(...)                         | controls(...)                    |
  * | sidebar(...)           | Scrollable history                 | [Edit] [Reload] [Archive] [Fork]  |
  * | New conversation       |   Saved message/tool cards         |----------------------------------|
  * |                        |   Server-observed pending messages | Controls & settings              |
  * | Conversations  Reload  |                                    | Agent picker                     |
  * | Filter by title or ID  |                                    | Read aloud / Auto-read / Stop    |
  * | Scrollable session list|------------------------------------| Live dictation / language        |
  * |                        |                                    | Preview / Compact view           |
  * |                        | Editable message composer          | Status / Reconnect               |
  * |                        | Agent warning / usage              | Rebuild & restart (if available) |
  * |                        | Send icon beside textarea          | DEBUG / Commands                 |
  * |                        |                                    | Account <username> / Log out     |
  * +------------------------+------------------------------------+----------------------------------+
  * }}}
  *
  * [[sidebar]] supplies conversation navigation, [[controls]] supplies the session title editor and action row, and
  * [[apply]] supplies only the transcript and composer. The session controls are mounted at the top of App's right
  * panel, not above the transcript. Fork opens the shared [[SessionCreateDialog]] to edit the default title and confirm
  * creation at the saved head; the source session and its draft remain unchanged.
  *
  * On phones (700px or narrower), the top row contains the YALLMO navigation opener, centered Chat/session caption,
  * quick microphone and three-dot settings opener. The left navigation and right settings panels become separate
  * dismissible drawers; only one opens at a time. The same settings controls stay mounted when the drawer closes or the
  * breakpoint changes. The navigation opener, microphone and settings opener float only while the normal top row is
  * offscreen. Transient notifications overlay the content and remain separate from inline recovery guidance.
  *
  * All components observe the same application-root [[ChatModel]]. Sending clears the composer but leaves it editable
  * for the next draft; only real server observations enter saved history, before turn completion. A local grey waiting
  * or notice card ends the transcript, including terminal errors. History follows new content only while near the
  * bottom. Mount-local state controls scrolling, not connection, draft or pending-turn ownership.
  */
private[webharness] object ChatView {

  /** New conversation resumes the local draft in Chat; existing-session navigation is application-owned. */
  def sidebar(
      model: ChatModel,
      openChat: () => Unit,
      selectedSession: Signal[Option[String]],
      selectSession: String => Unit
  ): HtmlElement = {
    val state = model.state.signal
    val includeArchived = Var(false)
    val query = Var("")
    val visible = state
      .map(_.sessions)
      .distinct
      .combineWith(includeArchived.signal, query.signal)
      .map(SessionPresentation.visible)
      .distinct
    val noMatches = visible.combineWith(query.signal).map((sessions, q) => q.trim.nonEmpty && sessions.isEmpty).distinct
    val filter = input(
      typ := "search",
      idAttr := "conversation-filter",
      placeholder := "Filter by title or ID",
      aria.controls := "conversation-results",
      autoComplete := "off",
      new HtmlAttr("autocorrect", StringAsIsCodec) := "off",
      new HtmlAttr("autocapitalize", StringAsIsCodec) := "none",
      spellCheck := false,
      value <-- query.signal,
      onInput.mapToValue --> query.writer
    )
    def running(turn: Option[ChatPendingTurn]) = turn match {
      case Some(value) => span(cls := "session-running", if value.recovering then " · Recovering" else " · Running")
      case None        => emptyNode
    }
    def draftIndicator(id: String): HtmlElement =
      span(
        cls := "muted",
        child.text <-- state
          .map(s => if s.conversations.get(id).exists(_.draft.trim.nonEmpty) then " · Draft" else "")
          .distinct
      )
    div(
      cls := "conversations",
      button(
        typ := "button",
        "New conversation",
        draftIndicator(""),
        child <-- state
          .map { s =>
            // A first turn already has a stable key but may not yet have a published sidebar row.
            s.pending.values.find(turn =>
              s.conversations.get(turn.conversation).exists(_.newSubmitted) &&
                !s.sessions.exists(_.id.value == turn.conversation)
            )
          }
          .distinct
          .map(running),
        idAttr := "new-conversation",
        disabled <-- state.map(s => !s.enabled || s.voiceBusy),
        onClick --> (_ => { model.resume(""); openChat() })
      ),
      div(
        cls := "conversation-heading",
        h2("Conversations"),
        button(typ := "button", "Reload", aria.label := "Reload conversations", onClick --> (_ => model.refresh()))
      ),
      p(
        cls := "error",
        role := "alert",
        hidden <-- state.map(_.listError.isEmpty),
        child.text <-- state.map(_.listError)
      ),
      div(
        cls := "conversation-filter",
        role := "search",
        aria.label := "Conversations",
        label(cls := "sr-only", forId := "conversation-filter", "Filter conversations by title or ID"),
        filter,
        button(
          typ := "button",
          aria.label := "Clear conversation filter",
          title := "Clear conversation filter",
          span(aria.hidden := true, "×"),
          hidden <-- query.signal.map(_.isEmpty),
          onClick --> (_ => { query.set(""); filter.ref.focus() })
        )
      ),
      label(
        cls := "conversation-archive-filter",
        input(typ := "checkbox", checked <-- includeArchived.signal, onChange.mapToChecked --> includeArchived.writer),
        " Show archived"
      ),
      p(
        cls := "muted conversation-filter-status",
        cls("sr-only") <-- noMatches.map(!_),
        role := "status",
        child.text <-- noMatches.map(if _ then "No matching conversations." else "")
      ),
      ul(
        idAttr := "conversation-results",
        cls := "session-list conversation-list",
        children <-- visible.split(_.id.value) { (id, _, summary) =>
          li(
            button(
              typ := "button",
              cls <-- selectedSession
                .map(selected => if selected.contains(id) then "session selected" else "session"),

              aria.current <-- selectedSession.map(selected => if selected.contains(id) then "true" else "false"),
              title := id,
              span(
                cls := "session-name",
                child.text <-- summary.map(s => SessionPresentation.displayName(id, s.info))
              ),
              span(
                cls := "muted",
                child.text <-- summary.map(s =>
                  s"${s.messageCount} messages" + (if s.meta.flatMap(_.archivedAt).nonEmpty then " · Archived"
                                                   else "")
                ),
                draftIndicator(id),
                child <-- state.map(s => (s.pending.get(id), s.running.contains(id))).distinct.map {
                  case (Some(turn), _) => running(Some(turn))
                  case (None, true)    => span(cls := "session-running", " · Running")
                  case _               => emptyNode
                }
              ),
              onClick --> (_ => selectSession(id))
            )
          )
        }
      )
    )
  }

  /** Agent selection in the shared right-hand settings panel, populated from configured agent IDs. */
  def agentSelect(model: ChatModel, busy: Signal[Boolean] = Val(false)): HtmlElement = {
    val state = model.state.signal
    val choices = state.map(s => (s.agents, s.current.agent.filter(s.agents.contains))).distinct
    select(
      cls := "agent-select",
      idAttr := "configured-agent",
      aria.label := "Configured agent",
      disabled <-- state.combineWith(busy).map { case (s, running) =>
        running || s.currentPending.nonEmpty
      },
      onChange.mapToValue --> model.selectAgent,
      // Options must exist before restoring the value, including after catalog changes.
      children <-- choices.map { case (agents, _) =>
        option(value := "", "Choose an agent") :: agents
          .map(id => option(value := AgentId.value(id), AgentId.value(id)))
      },
      value <-- choices.map { case (_, agent) => agent.map(AgentId.value).getOrElse("") }
    )
  }

  def generationCaption(action: ChatGeneration): String = action.mode match {
    case _: TurnGenerate.Mode.Regenerate => "Regenerate in new conversation"
    case TurnGenerate.Mode.Continue      => s"${action.label} from saved history"
  }

  /** A fresh selection per opening, independent of the composer and of shared history in other conversations. */
  def generationDialog(
      model: ChatModel,
      action: ChatGeneration,
      valid: Signal[Boolean],
      dismissed: () => Unit
  )(generate: AgentId => Unit): HtmlElement = {
    val state = model.state.now()
    val agents = state.agents
    val selected = Var(action.originalAgent.filter(agents.contains).orElse(state.current.agent.filter(agents.contains)))
    val card = dialogTag(
      cls := "chat-generation",
      aria.label := generationCaption(action),
      new HtmlAttr("closedby", StringAsIsCodec) := "any"
    )
    val dialog = card.ref.asInstanceOf[dom.HTMLDialogElement]
    card.amend(
      // Let the browser handle modal keys without dismissing the enclosing Graph inspector.
      onKeyDown --> (_.stopPropagation()),
      button(typ := "button", "Close", autoFocus := true, onClick --> (_ => dialog.close())),
      select(
        aria.label := "Agent",
        option(value := "", "Choose an agent"),
        agents.map(agent => option(value := AgentId.value(agent), AgentId.value(agent))),
        value <-- selected.signal.map(_.fold("")(AgentId.value)),
        onChange.mapToValue --> (value => selected.set(agents.find(AgentId.value(_) == value)))
      ),
      button(
        typ := "button",
        action.label,
        disabled <-- selected.signal.map(_.isEmpty),
        onClick.compose(_.withCurrentValueOf(valid)) --> { (_, available) =>
          if dialog.open && available then
            selected.now().foreach { agent =>
              dialog.close()
              generate(agent)
            }
        }
      ),
      // Browsers without closedby also target the dialog for clicks on its backdrop, padding and gaps.
      onClick --> { event =>
        if event.target == dialog && js.isUndefined(dialog.asInstanceOf[js.Dynamic].closedBy) then {
          val rect = dialog.getBoundingClientRect()
          if event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom
          then dialog.close()
        }
      },
      new EventProp[dom.Event]("close") --> (_ => dismissed()),
      onMountCallback(_ => dialog.showModal()),
      valid.combineWith(model.state.signal.map(_.agents).distinct) --> { (available, catalog) =>
        if !available || catalog != agents then dialog.close()
      },
      onUnmountCallback(_ => dialog.close())
    )
  }

  def shouldSend(input: KeyInput, mobile: Boolean): Boolean = !mobile && KeyboardControls.shouldSubmit(input)

  /** Leave Enter to the native textarea on phones, including when composing with an IME. */
  def sendOnEnter(send: () => Unit): Modifier[HtmlElement] = onKeyDown --> { event =>
    if shouldSend(WebKeyboard.input(event), ChatComposer.media.matches) then {
      event.preventDefault()
      if !event.repeat then send()
    }
  }

  /** Debug-only batch dictation; the mounted Chat view captures the draft cursor when starting. */
  def voiceControls(model: ChatModel, voice: VoiceModel, start: () => Unit): HtmlElement = {
    val state = voice.state.signal
    div(
      cls := "voice-controls",
      hidden <-- state.map(!_.available),
      button(
        typ := "button",
        cls := "voice-record live-settings-toggle",
        aria.pressed <-- state.map(_.busy.toString),
        aria.label <-- state.map(_.phase match {
          case VoicePhase.Idle         => "Start dictation"
          case VoicePhase.Preparing    => "Requesting microphone"
          case VoicePhase.Recording    => "Stop and transcribe"
          case VoicePhase.Stopping     => "Finishing recording"
          case VoicePhase.Uploading    => "Uploading recording"
          case VoicePhase.Transcribing => "Transcribing recording"
        }),
        child.text <-- state.map(_.phase match {
          case VoicePhase.Idle         => "🎤 Dictation"
          case VoicePhase.Preparing    => "Requesting microphone…"
          case VoicePhase.Recording    => "Stop"
          case VoicePhase.Stopping     => "Finishing recording…"
          case VoicePhase.Uploading    => "Uploading…"
          case VoicePhase.Transcribing => "Transcribing…"
        }),
        title := (if voice.supported then "Record up to 30 seconds; Space: stop and transcribe · Esc: discard"
                  else "Microphone capture requires HTTPS or localhost and AudioWorklet support"),
        disabled <-- state.combineWith(model.state.signal).map { (v, c) =>
          !voice.supported || !v.available || c.currentPending.nonEmpty ||
          (c.voiceBusy && !v.busy) || (v.busy && v.phase != VoicePhase.Recording)
        },
        // Prevent mouse focus from moving the textarea cursor before it is captured.
        onMouseDown.preventDefault --> (_ => ()),
        onClick --> (_ => if voice.state.now().phase == VoicePhase.Recording then voice.stop() else start())
      ),
      span(
        cls <-- state.map(s =>
          if s.phase == VoicePhase.Recording && s.seconds >= 25 then "voice-timer voice-limit" else "voice-timer"
        ),
        role := "timer",
        aria.label := "Recording time, maximum 30 seconds",
        hidden <-- state.map(_.phase != VoicePhase.Recording),
        child.text <-- state.map(s => f"00:${s.seconds}%02d / 00:30")
      ),
      button(
        typ := "button",
        hidden <-- state.map(!_.busy),
        "Discard",
        aria.label <-- state.map(s =>
          if s.phase == VoicePhase.Uploading || s.phase == VoicePhase.Transcribing then "Discard result"
          else "Discard recording"
        ),
        title := "Discard locally; already submitted agent work is not cancelled",
        onClick --> (_ => voice.cancel())
      )
    )
  }

  /** Page controls live in the shared right-hand panel, independently of the transcript. */
  def controls(
      model: ChatModel,
      titles: ConversationTitleModel,
      archives: ConversationArchiveModel,
      creations: GraphSessionCreateModel
  ): HtmlElement = {
    val state = model.state.signal
    val head = state
      .map(s =>
        Option
          .unless(s.current.creating || s.current.loading || s.current.failure.nonEmpty)(s.current.snapshot)
          .flatten
          .flatMap(_.messages.lastOption.map(_.id))
      )
      .distinct
    val attempt = head.combineWith(creations.attempts.signal).map((head, attempts) => head.flatMap(attempts.get))
    div(
      cls := "conversation-header chat-heading",
      ConversationTitleEditor(
        titles,
        state.map(s =>
          Option.when(s.active.nonEmpty && !s.current.creating) {
            val summary = s.sessions.find(_.id.value == s.active)
            val info = s.current.snapshot.flatMap(_.info).orElse(summary.flatMap(_.info))
            val meta = s.current.snapshot.flatMap(_.meta).orElse(summary.flatMap(_.meta))
            ConversationTitleTarget(SessionId.unsafe(s.active), info.flatMap(_.title), meta.fold(0L)(_.revision))
          }
        ),
        state.map(s => s.current.loading || s.voiceBusy || s.current.snapshot.isEmpty),
        headingPrefix = "",
        actions = Seq(
          button(
            typ := "button",
            "Reload",
            aria.label := "Reload history",
            idAttr := "reload-history",
            disabled <-- state.map(_.currentPending.nonEmpty),
            onClick --> (_ => model.reload())
          ),
          ConversationArchiveControl(model, archives),
          button(
            typ := "button",
            "Fork",
            idAttr := "fork-session",
            new HtmlAttr("aria-haspopup", StringAsIsCodec) := "dialog",
            disabled <-- head.combineWith(state, creations.enabled.signal, creations.attempts.signal).map {
              case (head, state, _, _) =>
                !state.enabled || state.currentPending.nonEmpty || state.voiceBusy || head
                  .forall(h => !creations.canCreate(h))
            },
            onClick.compose(_.withCurrentValueOf(head).map(_._2)) --> (_.foreach(creations.begin))
          )
        )
      ),
      p(
        role := "status",
        hidden <-- attempt.map(_.forall(a => !a.saving && a.notice.isEmpty)),
        child.text <-- attempt.map(_.fold("")(a => if a.saving then "Creating session…" else a.notice))
      ),
      button(
        typ := "button",
        "I reviewed sessions; allow another creation",
        hidden <-- attempt.map(_.forall(!_.reviewRequired)),
        onClick.compose(_.withCurrentValueOf(head).map(_._2)) --> (_.foreach(creations.reviewed))
      )
    )
  }

  /** Routed transcript and composer; `client` is reused by persisted-message attachment download controls. */
  def apply(
      model: ChatModel,
      client: OrchestratorWSClient,
      speech: MessageSpeech,
      voice: VoiceModel,
      liveVoice: LiveVoiceModel,
      liveStarts: EventStream[Unit],
      dictationStarts: EventStream[Unit],
      getMessage: fmgp.yallmo.model.MessageId => scala.concurrent.Future[
        fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
      ],
      compactView: Signal[Boolean] = Val(true)
  ): HtmlElement = {
    val state = model.state.signal
    val current = state.map(_.current)
    val recovery = new ToolRecoveryView(model, getMessage)
    val follow = Var(true)
    val transcript = div(
      cls := "chat-history",
      role := "log",
      aria.label := "Server-observed conversation messages",
      tabIndex := 0
    )
    def updateFollow(): Unit = {
      val element = transcript.ref
      follow.set(element.scrollHeight - element.scrollTop - element.clientHeight < 100)
    }
    // A scroll event may arrive after more messages have already extended the transcript.
    var followTarget = Option.empty[Double]
    def scrollToLatest(): Unit = {
      val element = transcript.ref
      element.scrollTop = element.scrollHeight
      followTarget = Some(element.scrollTop)
    }
    val progress = state
      .map(s => (s.currentPending, s.currentRunning))
      .distinct
      .map {
        case (Some(turn), _) =>
          Some(
            span(
              cls := "usage-progress",
              span(role := "status", if turn.recovering then "Recovering turn" else TurnProgress.working(turn.agent)),
              TurnProgress.timer(turn.startedAtNanos)
            )
          )
        case (None, true) => Some(span(cls := "usage-progress", "Running on server"))
        case _            => None
      }
    // Keep recovery and failure guidance in the transcript, not the live timer.
    val status = state.map { s =>
      val recovering = s.currentPending.exists(_.recovering)
      val waiting =
        if recovering then
          Option
            .when(s.current.notice.nonEmpty)(s.current.notice)
            .getOrElse("Recovering the original turn; no prompt will be resent…")
        else if s.currentRunning && s.currentPending.isEmpty then
          "This conversation is running on the server. You can use another conversation while it finishes."
        else if s.activitySupported && !s.activityReady then
          if s.activityError.nonEmpty then s.activityError else "Synchronizing server activity…"
        else ""
      (waiting, if recovering then "" else s.current.notice)
    }.distinct
    val history =
      current.map(c => (c.snapshot.toList.flatMap(_.messages.toList) ++ c.serverPending).distinctBy(_.id)).distinct
    val actions = state
      .distinctBy(s => (s.active, s.current.snapshot, s.current.failure, s.enabled, s.generationEnabled))
      .map(_.generationActions)
    val blocked = state.map(!_.canGenerate).distinct
    val requested = Var(Option.empty[(MessageId, ChatGeneration)])
    val pendingIds = current.map(_.serverPending.map(_.id).toSet).distinct
    val visibility: js.Function1[dom.Event, Unit] = _ => {
      val visible = dom.document.visibilityState != "hidden"
      // Visibility gates new auto-reads, not playback that has already started.
      model.visibilityChanged(visible)
    }
    val editor = textArea()
    var cursor = Option.empty[(String, Long, Int, Int)]
    def remember(element: dom.HTMLTextAreaElement): Unit = {
      val s = model.state.now()
      if element.value == s.current.draft then
        cursor = Some((s.active, s.current.draftVersion, element.selectionStart, element.selectionEnd))
    }
    def target(): VoiceDraftTarget = {
      if editor.ref == dom.document.activeElement then remember(editor.ref)
      val s = model.state.now()
      model.voiceTarget(cursor.collect {
        case (key, revision, start, end) if key == s.active && revision == s.current.draftVersion => (start, end)
      })
    }
    def card(initial: MessageSnapshot, message: Signal[MessageSnapshot]): HtmlElement =
      App.messageCard(
        initial,
        message,
        client,
        speech,
        pendingIds.map(_.contains(initial.id)),
        Some(getMessage),
        conversation = state.map(_.active).distinct,
        beforeRead = Seq(
          recovery.controls(initial),
          child <-- actions.map(_.get(initial.id)).distinct.map {
            case None         => emptyNode
            case Some(action) =>
              val caption = generationCaption(action)
              button(
                typ := "button",
                cls := "message-generate",
                title := caption,
                aria.label := s"$caption for message at ${MessageText.formatTimestamp(initial.timestamp)}",
                new HtmlAttr("aria-haspopup", StringAsIsCodec) := "dialog",
                span(aria.hidden := true, "↻"),
                disabled <-- blocked,
                onClick.mapTo(Some(initial.id -> action)) --> requested.writer
              )
          }
        ),
        knownMessages =
          () => model.state.now().current.snapshot.toList.flatMap(_.messages).iterator.map(m => m.id -> m).toMap
      )
    val inputRow = form()
    val composer = new ChatComposer(inputRow.ref, editor.ref)
    val chat = sectionTag()
    // Growing the editor shrinks the log without a new message or scroll event.
    val resize = new dom.ResizeObserver((_, _) => {
      if follow.now() then scrollToLatest() else updateFollow()
    })
    chat.amend(
      cls := "conversation-layout chat-main",
      MobileViewport.watch(chat, List(chat))(_ => ()),
      state.map(_.currentPending.nonEmpty).distinct.changes.filter(identity) --> (_ => composer.reset()),
      liveStarts --> (_ => liveVoice.start(target())),
      dictationStarts --> (_ => voice.start(target())),
      onMountCallback { _ =>
        dom.document.addEventListener("visibilitychange", visibility)
        resize.observe(transcript.ref)
        model.enter(dom.document.visibilityState != "hidden")
      },
      onUnmountCallback { _ =>
        speech.reset()
        resize.disconnect()
        model.leave()
        dom.document.removeEventListener("visibilitychange", visibility)
        voice.cancel(false)
        liveVoice.cancel()
      },
      state.map(_.active).distinct.changes --> (_ => {
        composer.reset(); speech.reset(); voice.cancel(false); liveVoice.cancel()
      }),
      model.completedReplies.events --> { reply =>
        if model.state.now().active == reply.conversation && model.state.now().enabled &&
          dom.document.visibilityState != "hidden"
        then speech.readReply(reply)
      },
      model.voiceInsertions.events --> { insertion =>
        val element = editor.ref
        val _ = dom.window.requestAnimationFrame { _ =>
          if element.isConnected && model.state.now().active == insertion.conversation &&
            element.value == insertion.text && dom.document.activeElement == element
          then element.setSelectionRange(insertion.cursor, insertion.cursor)
        }
      },
      transcript.amend(
        onScroll --> { _ =>
          if !followTarget.contains(transcript.ref.scrollTop) then updateFollow()
          followTarget = None
        },
        history.combineWith(status, compactView) --> { _ =>
          val _ = dom.window.requestAnimationFrame { _ =>
            if transcript.ref.isConnected then
              if follow.now() then scrollToLatest()
              else updateFollow() // A shorter transcript can reach the bottom without a scroll event.
          }
        },
        p(cls := "muted", hidden <-- current.map(!_.loading), role := "status", "Loading history…"),
        p(
          cls := "muted",
          hidden <-- history.map(_.nonEmpty),
          "No server-observed messages to display."
        ),
        div(
          cls := "messages",
          children <-- history
            .combineWith(compactView, recovery.marked)
            .map(ChatTranscript.entries)
            .split(entry => (entry.grouped, entry.id)) { (_, initialEntry, entry) =>
              if !initialEntry.grouped then card(initialEntry.messages.head, entry.map(_.messages.head))
              else
                detailsTag(
                  cls := "message-group",
                  // Distinct prevents streamed additions from overriding a manual expand/collapse.
                  onMountBind { context =>
                    entry.map(_.active).distinct --> { expanded =>
                      val details = context.thisNode.ref
                      if !expanded && details.contains(dom.document.activeElement) then
                        details.querySelector("summary").asInstanceOf[dom.HTMLElement].focus()
                      if expanded then details.setAttribute("open", "") else details.removeAttribute("open")
                    }
                  },
                  summaryTag(
                    child.text <-- entry.map(e =>
                      s"${e.messages.size} intermediate ${if e.messages.size == 1 then "message" else "messages"}"
                    )
                  ),
                  div(
                    cls := "message-group-content",
                    children <-- entry.map(_.messages).split(_.id) { (_, initial, message) => card(initial, message) }
                  )
                )
            },
          child <-- status.map {
            case ("", "")          => emptyNode
            case (waiting, notice) =>
              div(
                cls := "message message-fake",
                Option.when(waiting.nonEmpty)(span(role := "status", waiting)),
                Option.when(notice.nonEmpty)(p(cls := "chat-notice", role := "status", notice))
              )
          }
        )
      ),
      div(
        cls := "composer-edge",
        button(
          cls := "chat-jump",
          typ := "button",
          hidden <-- follow.signal.distinct,
          span(aria.hidden := true, "↓ "),
          "Jump to latest message",
          onClick --> { _ =>
            transcript.ref.focus()
            follow.set(true)
            scrollToLatest()
          }
        ),
        composer.grip
      ),
      child <-- requested.signal.map {
        case None               => emptyNode
        case Some((id, action)) =>
          val valid = actions.combineWith(blocked).map((current, busy) => !busy && current.get(id).contains(action))
          generationDialog(model, action, valid, () => requested.set(None))(model.generate(action, _))
      },
      div(
        cls := "composer",
        cls("composer-expanded") <-- composer.isExpanded,
        inputRow.amend(
          cls := "composer-input",
          onSubmit.preventDefault --> (_ => model.send()),
          label(cls := "sr-only", forId := "chat-composer", "Message"),
          editor.amend(
            idAttr := "chat-composer",
            rows <-- composer.initialRows,
            value <-- current.map(_.draft),
            placeholder <-- composer.hint,
            composer.autoFit(current.map(_.draft).distinct),
            onInput --> { event =>
              val element = event.target.asInstanceOf[dom.HTMLTextAreaElement]
              model.draft(element.value)
              remember(element)
            },
            onSelect --> (event => remember(event.target.asInstanceOf[dom.HTMLTextAreaElement])),
            onBlur --> (event => remember(event.target.asInstanceOf[dom.HTMLTextAreaElement])),
            onKeyUp --> (event => remember(event.target.asInstanceOf[dom.HTMLTextAreaElement])),
            onClick --> (event => remember(event.target.asInstanceOf[dom.HTMLTextAreaElement])),
            sendOnEnter(() => model.send())
          ),
          button(
            typ := "submit",
            cls := "composer-send",
            aria.label := "Send",
            title := "Send message",
            span(aria.hidden := true, "↑"),
            disabled <-- state.map(!_.canSend)
          )
        ),
        p(
          cls := "agent-warning",
          role := "status",
          hidden <-- state.map(!_.needsAgent),
          "Choose an agent to send."
        ),
        UsageFooter(
          history,
          current
            .map(c =>
              if c.loading then " · loading"
              else if c.reloadRequired || c.reviewRequired || !c.feedReady then " · not live"
              else ""
            )
            .distinct,
          composer.hideUsage,
          progress
        ).amend(idAttr := "chat-usage")
      )
    )
  }
}
