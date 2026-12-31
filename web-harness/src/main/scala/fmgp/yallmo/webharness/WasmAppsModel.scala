package fmgp.yallmo.webharness

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.tool.{FunctionKey, WasmArtifact, WasmFile}
import scala.concurrent.{ExecutionContext, Future}

private[webharness] object WasmAppsModel {
  final case class Build(result: MessageSnapshot, artifact: WasmArtifact) {
    def id: MessageId = result.id

    def runnableFile: Either[String, WasmFile] =
      if artifact.runtime != WasmArtifact.BloodUiRuntime then
        Left(s"This Harness cannot run ${artifact.runtime}. You can still inspect the build.")
      else
        artifact.validate.left
          .map(reason => s"Invalid build: $reason. Ask for a new build.")
          .map(_.files.head)
  }

  def confirmedBuild(message: MessageSnapshot, pending: Boolean = false): Option[Build] =
    Option.when(!pending && message.role == "tool_result")(message.artifact).flatten.map(Build(message, _))

  /** The session supplies root-to-head confirmed history; presentation does not reorder by wall-clock time or name. */
  def branchBuilds(messages: Seq[MessageSnapshot]): List[Build] =
    messages.reverseIterator.flatMap(confirmedBuild(_)).toList

  private val MaxSourceAncestors = 128
  private val SourceUnavailable =
    "Source unavailable: the recorded Blood tool call could not be verified for this build."

  /** Follow only this result's parent chain. An older use or a globally matching tool-call ID is not a source pair. */
  def source(
      build: Build,
      known: Map[MessageId, MessageSnapshot],
      read: MessageId => Future[MessageSnapshot],
      cancelled: () => Boolean
  )(using ExecutionContext): Future[Either[String, String]] = {
    val unavailable = Future.successful(Left(SourceUnavailable))
    val result = build.result
    def extract(message: MessageSnapshot): Either[String, String] =
      message.content
        .flatMap(ToolCallContent.bloodSource(message.role, message.toolName, _))
        .toRight(SourceUnavailable)

    def search(parent: Option[MessageId], seen: Set[MessageId]): Future[Either[String, String]] =
      parent.filter(id => !cancelled() && !seen(id) && seen.size <= MaxSourceAncestors) match {
        case None     => unavailable
        case Some(id) =>
          known.get(id).fold(read(id))(Future.successful).flatMap { ancestor =>
            if cancelled() || ancestor.id != id || ancestor.role == "user" then unavailable
            else if ancestor.toolCallId == result.toolCallId && ancestor.role == "tool_result" then unavailable
            else if ancestor.toolCallId == result.toolCallId && ancestor.role == "tool_call" then
              if ancestor.toolName != result.toolName then unavailable
              else if ancestor.content.nonEmpty then Future.successful(extract(ancestor))
              else
                read(id).map { full =>
                  if cancelled() || full.copy(content = None) != ancestor then Left(SourceUnavailable)
                  else extract(full)
                }
            else search(ancestor.parentId, seen + id)
          }
      }

    if result.toolCallId.isEmpty || !result.toolName.contains(FunctionKey.bloodcode) ||
      build.artifact.producer != WasmArtifact.BloodProducer
    then unavailable
    else search(result.parentId, Set(result.id))
  }
}
