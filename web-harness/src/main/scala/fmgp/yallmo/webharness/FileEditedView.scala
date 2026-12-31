package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import com.raquo.laminar.keys.EventProp
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.tool.{AppliedEdit, FileEdited, FilesystemWriteToolDefinition}
import fmgp.yallmo.tool.FilesystemWriteToolDefinition.Replacement
import org.scalajs.dom
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

private[webharness] object FileEditedView {
  final case class Hunk(position: AppliedEdit, replacement: Replacement)
  final case class Diff(path: String, hunks: Vector[Hunk])

  def positions(result: MessageSnapshot): Option[Vector[AppliedEdit]] =
    if result.role == "tool_result" && result.toolName.contains(FilesystemWriteToolDefinition.Edit) then
      result.appliedEdits.filter(FileEdited.validEdits)
    else None

  def summary(result: MessageSnapshot): Option[String] = positions(result).map(edits => FileEdited.summary(edits.size))

  def diff(
      result: MessageSnapshot,
      known: Map[MessageId, MessageSnapshot],
      read: MessageId => Future[MessageSnapshot],
      cancelled: () => Boolean
  )(using ExecutionContext): Future[Option[Diff]] = positions(result) match {
    case None        => Future.successful(None)
    case Some(edits) =>
      ToolCallContent.originalCall(result, known, read, cancelled).map { call =>
        for {
          arguments <- call.flatMap(_.content)
          parsed <- FilesystemWriteToolDefinition.edit.decode(arguments).toOption
          if parsed.edits.size == edits.size
          hunks = edits.zip(parsed.edits).map(Hunk.apply).sortBy(h => (h.position.startLine, h.position.startColumn))
        } yield Diff(parsed.path, hunks)
      }
  }

  def apply(
      result: MessageSnapshot,
      summaryText: String,
      known: () => Map[MessageId, MessageSnapshot],
      read: Option[MessageId => Future[MessageSnapshot]]
  )(using ExecutionContext): HtmlElement =
    div(
      p(summaryText),
      read.map { fetch =>
        val body = Var[HtmlElement](p(role := "status", "Loading edit diff…"))
        var requested = false
        var mounted = false
        detailsTag(
          cls := "file-edit-diff",
          summaryTag("Show edit diff"),
          child <-- body.signal,
          onMountCallback(_ => mounted = true),
          onUnmountCallback(_ => mounted = false),
          new EventProp[dom.Event]("toggle") --> { event =>
            if event.currentTarget.asInstanceOf[dom.Element].hasAttribute("open") && !requested then {
              requested = true
              diff(result, known(), fetch, () => !mounted).onComplete {
                case _ if !mounted              => ()
                case Success(Some(changes))     => body.set(renderDiff(changes))
                case Success(None) | Failure(_) => body.set(p(role := "status", "Original edit arguments unavailable."))
              }
            }
          }
        )
      }
    )

  private def renderDiff(diff: Diff): HtmlElement =
    div(
      p("Requested replacements in ", code(diff.path)),
      ol(
        diff.hunks.map { hunk =>
          li(
            p(s"Original line ${hunk.position.startLine}, column ${hunk.position.startColumn}"),
            snippet("Removed", "−", "file-edit-removed", hunk.replacement.oldText),
            snippet("Added", "+", "file-edit-added", hunk.replacement.newText)
          )
        }
      )
    )

  private val PreviewChars = 512

  def previewText(text: String): String =
    if text.length <= PreviewChars then text
    else text.take(if text.charAt(PreviewChars - 1).isHighSurrogate then PreviewChars - 1 else PreviewChars) + "…"

  private def snippet(label: String, sign: String, kind: String, text: String): HtmlElement = {
    val preview = previewText(text)
    val expanded = Var(false)
    val body = if text.isEmpty then span(cls := "muted", "(empty)")
    else
      pre(
        tabIndex := 0,
        role := "region",
        aria.label := s"$label text",
        code(child.text <-- expanded.signal.map(if _ then text else preview))
      )
    div(
      cls := kind,
      p(span(aria.hidden := true, s"$sign "), label),
      body,
      Option.when(preview != text)(
        button(
          typ := "button",
          aria.expanded <-- expanded.signal,
          child.text <-- expanded.signal.map(if _ then s"Show less $label text" else s"Show full $label text"),
          onClick --> (_ => expanded.update(!_))
        )
      )
    )
  }
}
