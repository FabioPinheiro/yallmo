package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.webharness.WasmAppsModel.Build
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

private[webharness] object WasmAppsView {
  private type Read = MessageId => Future[MessageSnapshot]

  private def label(build: Build): String = {
    val a = build.artifact
    val bytes = a.files.map(_.size).sum
    s"${a.producer} · ${a.runtime} · ${(bytes + 1023) / 1024} KiB"
  }

  def card(build: Build): HtmlElement =
    div(
      cls := "wasm-card",
      div(strong(build.artifact.name), div(cls := "muted", label(build))),
      a(href := WasmTarget.href(build.id), "Open application")
    )

  def apply(
      client: OrchestratorWSClient,
      connected: Signal[Boolean],
      branch: () => Seq[MessageSnapshot],
      read: Read
  ): HtmlElement = {
    val target = Var(WasmTarget.parse(dom.window.location.hash))
    sectionTag(
      cls := "page wasm-page",
      windowEvents(_.onHashChange) --> (_ => target.set(WasmTarget.parse(dom.window.location.hash))),
      child <-- target.signal.combineWith(connected).distinct.map {
        case (_, false)                => p(role := "status", "Waiting for a connection…")
        case (WasmTarget.Invalid, _)   => div(p(role := "alert", "Invalid build link."), back())
        case (WasmTarget.Picker, _)    => picker(client, branch())
        case (WasmTarget.Build(id), _) =>
          val history = branch()
          val known = history.iterator.map(m => m.id -> m).toMap
          val selected = known.get(id).fold(read(id))(Future.successful)
          div(
            back(),
            child <-- EventStream
              .fromFuture(
                selected
                  .map { message =>
                    WasmAppsModel
                      .confirmedBuild(message)
                      .filter(_.id == id)
                      .fold[HtmlElement](
                        p(role := "alert", "This message has no application.")
                      )(build => preview(build, client, known, read))
                  }
                  .recover { case NonFatal(_) => p(role := "alert", "Build unavailable. Check the link or reconnect.") }
              )
              .startWith(p(role := "status", "Opening build…"))
          )
      }
    )
  }

  private def back(): HtmlElement = a(href := ViewRoute.Wasm.href, "← All WASM Apps")

  /** Only the picker requests the paged inventory. Deep links work directly, even with no conversation selected. */
  private def picker(client: OrchestratorWSClient, branch: Seq[MessageSnapshot]): HtmlElement = {
    val current = WasmAppsModel.branchBuilds(branch)
    val selected = current.map(_.id).toSet
    val others = Var[HtmlElement](p(role := "status", "Finding builds…"))
    var subscription = Option.empty[EventSubscription]
    def entries(builds: List[Build]): HtmlElement = div(
      cls := "wasm-list",
      builds.map { build =>
        a(
          cls := "wasm-card",
          href := WasmTarget.href(build.id),
          div(strong(build.artifact.name), div(cls := "muted", label(build))),
          span(
            cls := "muted",
            MessageText.formatTimestamp(build.result.timestamp),
            " · ",
            code(MessageId.value(build.id).takeRight(10))
          )
        )
      }
    )
    div(
      h1("WASM Apps"),
      p(cls := "muted", "Choose a saved build. Apps run locally only when you press Run."),
      if current.isEmpty then emptyMod else div(h2("Current branch"), entries(current)),
      child <-- others.signal,
      onMountCallback { _ =>
        val sub = client.subscribeEvents(_ => ())
        subscription = Some(sub)
        sub.result.onComplete { result =>
          if subscription.contains(sub) then {
            sub.cancel()
            subscription = None
            others.set(result match {
              case Failure(_) =>
                p(role := "alert", "Cannot list saved builds. Open an application from Chat or reconnect.")
              case Success(page) =>
                val builds = page.messages.iterator
                  .filterNot(m => selected(m.id))
                  .flatMap(WasmAppsModel.confirmedBuild(_))
                  .toList
                  .sortBy(_.result.timestamp)
                  .reverse
                if builds.nonEmpty then
                  div(h2(if current.isEmpty then "Saved builds" else "Other builds"), entries(builds))
                else if current.isEmpty then
                  p("No builds yet. Ask an agent with BloodCode enabled to create an interactive app.")
                else span()
            })
          }
        }
      },
      onUnmountCallback { _ => subscription.foreach(_.cancel()); subscription = None }
    )
  }

  private def preview(
      build: Build,
      client: OrchestratorWSClient,
      known: Map[MessageId, MessageSnapshot],
      read: Read
  ): HtmlElement = {
    val panel = Var("Preview")
    val source = Var("Loading source…")
    val log = Var(List("Build saved. Not executed."))
    val active = Var(false)
    val error = Var(build.runnableFile.left.toOption)
    val surface = div(cls := "wasm-surface", onKeyDown --> (_.stopPropagation()), onKeyUp --> (_.stopPropagation()))
    var mounted = true
    var generation = 0
    var sourceRequested = false
    var worker = Option.empty[js.Dynamic]
    var cached = Option.empty[Uint8Array]
    def record(line: String): Unit = log.update(lines => (lines :+ line).takeRight(50))
    def retire(): Unit = {
      generation += 1
      worker.foreach(_.stop())
      worker = None
    }
    def start(): Unit = build.runnableFile.foreach { file =>
      retire()
      val current = generation
      def retired = !mounted || current != generation
      def failed(reason: String): Unit = if !retired then {
        retire()
        error.set(Some(reason))
        active.set(false)
        record(reason)
      }
      active.set(true)
      error.set(None)
      panel.set("Preview")
      record(if cached.nonEmpty then "Restarting locally…" else "Loading application…")
      val load = cached.fold(client.readWasmFile(file, () => retired).map { bytes =>
        val data = new Uint8Array(bytes.length)
        bytes.indices.foreach(i => data(i) = (bytes(i) & 0xff).toShort)
        data
      })(Future.successful)
      load.onComplete {
        case _ if retired  => ()
        case Failure(_)    => failed("Could not load the saved module. Check the connection and try again.")
        case Success(data) =>
          cached = Some(data)
          try {
            val onError: js.Function1[String, Unit] = reason => failed(reason)
            val onQuit: js.Function0[Unit] = () =>
              if !retired then {
                retire()
                active.set(false)
                record("Application exited.")
              }
            worker = Some(js.Dynamic.global.YallmoBloodUI.mount(surface.ref, data, onError, onQuit))
            record("Started local worker.")
          } catch { case NonFatal(_) => failed("Blood UI is unavailable in this browser.") }
      }
    }
    def choose(name: String): Unit = {
      panel.set(name)
      if name == "Source" && !sourceRequested then {
        sourceRequested = true
        WasmAppsModel.source(build, known, read, () => !mounted).onComplete {
          case _ if !mounted   => ()
          case Success(result) => source.set(result.merge)
          case Failure(_)      => source.set("Source unavailable. Check the connection or reopen this build.")
        }
      }
    }
    div(
      cls := "wasm-build",
      onUnmountCallback { _ => mounted = false; retire(); cached = None },
      h1(build.artifact.name),
      div(cls := "muted", label(build), " · ", MessageText.formatTimestamp(build.result.timestamp)),
      div(
        cls := "wasm-toolbar",
        List("Preview", "Source", "Console").map { name =>
          button(
            typ := "button",
            name,
            aria.pressed <-- panel.signal.map(_ == name).map(_.toString),
            onClick --> (_ => choose(name))
          )
        },
        button(
          typ := "button",
          cls := "wasm-run",
          disabled := build.runnableFile.isLeft,
          child.text <-- active.signal.map(if _ then "Restart" else "Run"),
          onClick --> (_ => start())
        ),
        button(
          typ := "button",
          "Stop",
          hidden <-- active.signal.map(!_),
          onClick --> { _ =>
            retire(); active.set(false); record("Stopped.")
          }
        )
      ),
      p(
        cls := "error",
        role := "alert",
        hidden <-- error.signal.map(_.isEmpty),
        child.text <-- error.signal.map(_.getOrElse(""))
      ),
      div(
        hidden <-- panel.signal.map(_ != "Preview"),
        div(
          cls := "wasm-stage",
          p(cls := "muted", hidden <-- active.signal, "Press Run to start this app in your browser."),
          surface
        ),
        p(cls := "muted", "Input and results stay in this browser. Stopping resets the app.")
      ),
      pre(cls := "skill-source", hidden <-- panel.signal.map(_ != "Source"), code(child.text <-- source.signal)),
      pre(
        cls := "skill-source",
        hidden <-- panel.signal.map(_ != "Console"),
        child.text <-- log.signal.map(_.mkString("\n"))
      )
    )
  }
}
