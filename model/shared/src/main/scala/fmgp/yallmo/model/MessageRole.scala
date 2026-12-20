package fmgp.yallmo.model

/** A provider-neutral transcript role. `wireName` is the public transcript label, not a provider role. */
enum MessageRole(val wireName: String) {
  case System extends MessageRole("system")
  case Developer extends MessageRole("developer")
  case User extends MessageRole("user")
  case Assistant extends MessageRole("assistant")
  case ToolCall extends MessageRole("tool_call")
  case ToolResult extends MessageRole("tool_result")
  case Context extends MessageRole("context")
  case Reasoning extends MessageRole("reasoning")
  case Workspace extends MessageRole("workspace_changed")
}

object MessageRole {
  private lazy val byWireName = values.iterator.map(role => role.wireName -> role).toMap

  def fromWireName(value: String): Option[MessageRole] = byWireName.get(value)

  /** Where an input belongs. A mapping does not serialize the payload or enable a provider. */
  enum Placement {
    case MessageEntry(role: String)
    case SystemField
    case ContentBlock(messageRole: String, blockType: String)
    case LatestReminderWhenApplicable
    case AdapterSpecific
    case Omit
  }
  import Placement.*

  /** Context stays labeled user content; a tool call is encoded on an assistant message. */
  def openAiChatCompletions(role: MessageRole): Placement = role match {
    case System                => MessageEntry("system")
    case Developer             => MessageEntry("developer")
    case User | Context        => MessageEntry("user")
    case Assistant | ToolCall  => MessageEntry("assistant")
    case ToolResult            => MessageEntry("tool")
    case Reasoning | Workspace => Omit
  }

  def bedrockConverse(role: MessageRole): Placement = role match {
    case System | Developer  => SystemField
    case User                => MessageEntry("user")
    case Assistant           => MessageEntry("assistant")
    case ToolCall            => ContentBlock("assistant", "toolUse")
    case ToolResult          => ContentBlock("user", "toolResult")
    case Context | Reasoning => AdapterSpecific
    case Workspace           => Omit
  }

  /** `latest_reminder` is a conditional hint, not a role to send on every DeepSeek endpoint. */
  def deepSeek(role: MessageRole): Placement = role match {
    case System | Developer   => MessageEntry("system")
    case User                 => MessageEntry("user")
    case Assistant | ToolCall => MessageEntry("assistant")
    case ToolResult           => MessageEntry("tool")
    case Context              => LatestReminderWhenApplicable
    case Reasoning            => AdapterSpecific
    case Workspace            => Omit
  }
}
