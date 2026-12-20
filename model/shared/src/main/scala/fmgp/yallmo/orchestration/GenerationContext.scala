package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.tool.{FunctionCall, FunctionCallId}

/** A saved user task and its original prompt, selected from authoritative stored history.
  *
  * TODO GenerationContext is not a great name IMO
  *
  * User for request to:
  *   - Continue: execute an unfinished saved task—no answer is being regenerated.
  *   - Regenerate: find the original task behind an existing answer.
  */
final case class GenerationContext(promptId: MessageId, task: AgentTask)

/** Pure history eligibility and prompt selection, independent of session creation, admission and execution. */
object GenerationContext {

  /** Header-only projections may not have the body yet. A missing body is not evidence of blank text. */
  final case class Segment(
      id: MessageId,
      role: String,
      phase: Option[AssistantPhase],
      content: Option[String],
      hasBlobs: Boolean
  )

  // object Segment {
  //   // FIXME fix the api of the method regeneratableAnswers(message: SessionSnapshot)
  //   def fromMessage(message: SessionSnapshot): Segment = ???
  // }

  /** A phase describes text, not the end of a task. Both phased and older answers must be the last response segment
    * before the next prompt or head. Developer guidance can precede the next prompt without hiding the previous answer.
    * Full tool identities are checked separately against stored payloads.
    */
  def regeneratableAnswers(history: Iterator[Segment]): Set[MessageId] = {
    val answers = Set.newBuilder[MessageId]
    var validPrompt = false
    var pendingCalls = 0
    var candidate = Option.empty[MessageId]
    while history.hasNext do {
      val item = history.next()
      def nonblank = item.content.forall(_.trim.nonEmpty)
      MessageRole.fromWireName(item.role) match {
        case Some(MessageRole.User) =>
          if pendingCalls != 0 then return answers.result()
          candidate.foreach(answers += _)
          candidate = None
          validPrompt = !item.hasBlobs && nonblank
        case Some(MessageRole.Assistant) =>
          candidate = Option.when(
            validPrompt && pendingCalls == 0 && nonblank && !item.phase.contains(AssistantPhase.Commentary)
          )(item.id)
        case Some(MessageRole.Reasoning) | Some(MessageRole.Workspace) => ()
        case Some(MessageRole.Developer)                               =>
          // Header-only callers cannot see the rendering snapshot. Keep the candidate until the next prompt,
          // but never let developer guidance itself extend the task or establish a new one.
          validPrompt = false
        case Some(MessageRole.ToolCall) =>
          candidate = None
          pendingCalls += 1
        case Some(MessageRole.ToolResult) =>
          if pendingCalls == 0 then return answers.result()
          candidate = None
          pendingCalls -= 1
        case _ =>
          candidate = None
          validPrompt = false
      }
    }
    if validPrompt then candidate.foreach(answers += _)
    answers.result()
  }

  /** Selects the unfinished task at the session's current saved head. No caller-supplied head is required. */
  def continueFrom(session: Session): Either[YallmoError, GenerationContext] = {
    val messages = session.messages
    val visible = messages.filter(message => !message.payload.isInstanceOf[MessagePayload.Workspace])
    for {
      _ <- validateAncestry(messages)
      context <- visible.lastOption.map(_.payload) match {
        case Some(_: MessagePayload.User) | Some(_: MessagePayload.ToolOutput) =>
          for {
            prompt <- latestPrompt(messages)
            _ <- ToolExchanges.validate(messages)
            _ <- Either.cond(
              messages.reverseIterator.takeWhile(_.id != prompt.promptId).forall { message =>
                message.payload match {
                  case MessagePayload.Assistant(_, phase) => !phase.contains(AssistantPhase.FinalAnswer)
                  case _: MessagePayload.Reasoning | _: MessagePayload.ToolCall | _: MessagePayload.ToolOutput |
                      _: MessagePayload.Workspace =>
                    true
                  case _ => false
                }
              },
              (),
              YallmoError.InvalidMessage("Tool results do not belong to an unfinished task")
            )
          } yield prompt
        case _ => Left(YallmoError.InvalidMessage("Generation requires a saved prompt or completed tool results"))
      }
    } yield context
  }

  /** Selects the original prompt for an eligible historical answer. The application may fork there before generating;
    * the source need not still end at a previously observed head.
    */
  def forAnswer(session: Session, answerId: MessageId): Either[YallmoError, GenerationContext] = {
    val messages = session.messages
    val segments = messages.iterator.map { message =>
      val payload = message.payload
      payload match {
        case MessagePayload.User(text) => Segment(message.id, payload.role.wireName, None, Some(text), false)
        case MessagePayload.Assistant(text, phase) =>
          Segment(message.id, payload.role.wireName, phase, Some(text), false)
        case _ => Segment(message.id, payload.role.wireName, None, None, payload.blobIds.nonEmpty)
      }
    }
    for {
      _ <- validateAncestry(messages)
      _ <- Either.cond(
        regeneratableAnswers(segments).contains(answerId),
        (),
        YallmoError.InvalidMessage("No terminal assistant answer for this prompt")
      )
      ancestry = messages.takeWhile(_.id != answerId)
      prompt <- latestPrompt(ancestry)
      _ <- ToolExchanges.validate(ancestry)
    } yield prompt
  }

  private def validateAncestry(messages: Seq[Message]): Either[YallmoError, Unit] =
    Either.cond(
      messages.nonEmpty && messages.head.parentId.isEmpty &&
        !messages.iterator.zip(messages.iterator.drop(1)).exists { case (parent, child) =>
          !child.parentId.contains(parent.id)
        },
      (),
      YallmoError.InvalidMessage("Incomplete session ancestry")
    )

  private def latestPrompt(messages: Seq[Message]): Either[YallmoError, GenerationContext] =
    messages.reverseIterator.find(_.payload.role == MessageRole.User) match {
      case Some(Message(id, MessageData(_, _, _, MessagePayload.User(text)), _)) if text.trim.nonEmpty =>
        Right(GenerationContext(id, AgentTask(text)))
      case _ => Left(YallmoError.InvalidMessage("No nonblank user task in this history"))
    }
}

/** Complete independent exchanges only. A call cannot span a new user task or be paired twice. */
private[orchestration] object ToolExchanges {
  def validate(messages: Seq[Message], requireTaskBoundaries: Boolean = true): Either[YallmoError, Unit] =
    messages
      .foldLeft[Either[YallmoError, (Map[FunctionCallId, FunctionCall], Set[FunctionCallId])]](
        Right((Map.empty, Set.empty))
      ) { (state, message) =>
        state.flatMap { case (calls, outputs) =>
          def invalid = Left(YallmoError.InvalidMessage("Invalid or incomplete tool exchange"))
          message.payload match {
            case MessagePayload.ToolCall(call) =>
              if calls.contains(call.id) || call.id.value.trim.isEmpty || call.validate.isLeft then invalid
              else Right((calls.updated(call.id, call), outputs))
            case MessagePayload.ToolOutput(output) =>
              if outputs(output.callId) || !calls
                  .get(output.callId)
                  .exists(call => call.name == output.name && call.workspace == output.workspace) ||
                output.validate.isLeft
              then invalid
              else Right((calls, outputs + output.callId))
            case payload if requireTaskBoundaries && payload.role == MessageRole.User && calls.size != outputs.size =>
              invalid
            case _ => Right((calls, outputs))
          }
        }
      }
      .flatMap { case (calls, outputs) =>
        Either.cond(calls.keySet == outputs, (), YallmoError.InvalidMessage("Incomplete tool exchange"))
      }
}
