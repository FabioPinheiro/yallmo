package fmgp.yallmo.webharness

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.tool.{BashToolDefinition, FunctionKey}
import scala.concurrent.{ExecutionContext, Future}
import zio.json.*
import zio.json.ast.Json

/** Decode known code/command-only contracts; unknown or malformed calls keep their JSON display. */
private[webharness] object ToolCallContent {
  private val MaxCallAncestors = 128

  /** Neither an older exchange nor a globally matching tool-call ID can supply this result's arguments. */
  def originalCall(
      result: MessageSnapshot,
      known: Map[MessageId, MessageSnapshot],
      read: MessageId => Future[MessageSnapshot],
      cancelled: () => Boolean
  )(using ExecutionContext): Future[Option[MessageSnapshot]] = {
    val unavailable = Future.successful(None)
    def search(parent: Option[MessageId], seen: Set[MessageId]): Future[Option[MessageSnapshot]] =
      parent.filter(id => !cancelled() && !seen(id) && seen.size <= MaxCallAncestors) match {
        case None     => unavailable
        case Some(id) =>
          known.get(id).fold(read(id))(Future.successful).flatMap { ancestor =>
            if cancelled() || ancestor.id != id || ancestor.role == "user" then unavailable
            else if ancestor.toolCallId == result.toolCallId && ancestor.role == "tool_result" then unavailable
            else if ancestor.toolCallId == result.toolCallId && ancestor.role == "tool_call" then
              if ancestor.toolName != result.toolName then unavailable
              else if ancestor.content.nonEmpty then Future.successful(Some(ancestor))
              else
                read(id).map { full =>
                  Option.when(!cancelled() && full.copy(content = None) == ancestor && full.content.nonEmpty)(full)
                }
            else search(ancestor.parentId, seen + id)
          }
      }

    if result.toolCallId.isEmpty || result.toolName.isEmpty || result.role != "tool_result" then unavailable
    else search(result.parentId, Set(result.id))
  }

  def scalaSource(role: String, toolName: Option[FunctionKey], arguments: String): Option[String] =
    singleStringArgument(role, toolName, arguments, FunctionKey.scalamode, "code")

  def bloodSource(role: String, toolName: Option[FunctionKey], arguments: String): Option[String] =
    singleStringArgument(role, toolName, arguments, FunctionKey.bloodcode, "code")

  def bashCommand(role: String, toolName: Option[FunctionKey], arguments: String): Option[String] =
    singleStringArgument(role, toolName, arguments, BashToolDefinition.Execute, "command")

  private def singleStringArgument(
      role: String,
      toolName: Option[FunctionKey],
      arguments: String,
      expectedTool: FunctionKey,
      field: String
  ): Option[String] =
    Option.when(role == "tool_call" && toolName.contains(expectedTool))(arguments).flatMap { text =>
      text
        .fromJson[Json]
        .toOption
        .collect {
          case Json.Obj(fields) if fields.size == 1 && fields.head._1 == field => fields.head._2
        }
        .collect { case Json.Str(source) => source }
    }
}
