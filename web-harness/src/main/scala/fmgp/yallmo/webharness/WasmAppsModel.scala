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

  private val SourceUnavailable =
    "Source unavailable: the recorded Blood tool call could not be verified for this build."

  def source(
      build: Build,
      known: Map[MessageId, MessageSnapshot],
      read: MessageId => Future[MessageSnapshot],
      cancelled: () => Boolean
  )(using ExecutionContext): Future[Either[String, String]] = {
    val result = build.result
    if !result.toolName.contains(FunctionKey.bloodcode) || build.artifact.producer != WasmArtifact.BloodProducer then
      Future.successful(Left(SourceUnavailable))
    else
      ToolCallContent.originalCall(result, known, read, cancelled).map { call =>
        call
          .flatMap(message => message.content.flatMap(ToolCallContent.bloodSource(message.role, message.toolName, _)))
          .toRight(SourceUnavailable)
      }
  }
}
