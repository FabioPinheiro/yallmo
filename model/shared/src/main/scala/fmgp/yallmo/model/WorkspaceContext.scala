package fmgp.yallmo.model

import zio.json.*
import zio.json.internal.{RetractReader, Write}

/** A starting location, not a filesystem capability or a containment root. Here leaves the tool's existing binding
  * unchanged. SSH identifies a configured target by name, never by credentials or a live transport.
  */
enum WorkspaceContext {
  case Here
  case Local(cwd: String)
  case SSH(machine: MachineId, cwd: String)
}

object WorkspaceContext {

  /** Resolve chronological accepted ancestry only, never inventory order, call destinations or output text. Here
    * preserves legacy history; composition supplies its configured local directory for routed operations.
    */
  def fromHistory(accepted: Seq[MessagePayload]): WorkspaceContext =
    accepted.reverseIterator
      .collectFirst { case MessagePayload.WorkspaceChanged(workspace) => workspace }
      .getOrElse(Here)

  private val location = JsonDecoder.string.mapOrFail[WorkspaceContext] {
    case s"CWD:$cwd" if cwd.nonEmpty          => Right(Local(cwd))
    case s"SSH:$machine:$cwd" if cwd.nonEmpty => MachineId.from(machine).map(SSH(_, cwd))
    case _                                    => Left("Expected CWD:<path> or SSH:<remote-name>:<path>")
  }

  /** Here exists only as a missing field, not as an explicit JSON value (including null). */
  given JsonCodec[WorkspaceContext] = JsonCodec(
    new JsonEncoder[WorkspaceContext] {
      override def isNothing(value: WorkspaceContext): Boolean = value == Here
      def unsafeEncode(value: WorkspaceContext, indent: Option[Int], out: Write): Unit = {
        val text = value match {
          case Local(cwd) if cwd.nonEmpty        => s"CWD:$cwd"
          case SSH(machine, cwd) if cwd.nonEmpty => s"SSH:${MachineId.value(machine)}:$cwd"
          case Here => throw new IllegalArgumentException("Here must be omitted, not encoded as a JSON value")
          case _    => throw new IllegalArgumentException("Workspace directory must not be empty")
        }
        JsonEncoder.string.unsafeEncode(text, indent, out)
      }
    },
    new JsonDecoder[WorkspaceContext] {
      override def unsafeDecodeMissing(trace: List[JsonError]): WorkspaceContext = Here
      def unsafeDecode(trace: List[JsonError], in: RetractReader): WorkspaceContext = location.unsafeDecode(trace, in)
    }
  )
}
