package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.skill.SkillRef
import fmgp.yallmo.tool.SkillLoaded

/** Temporary payload snapshot for one turn's provider rendering, not an independent transcript owner. Ordinary
  * execution derives a fresh snapshot from ManagedHistory each turn. Invocation uses only its temporary input.
  *
  * Callers must explicitly supply executionId: Some(existingId) during execution, or None for contextless fixtures and
  * idle/restored client snapshots. Copies and refreshed snapshots retain the same execution identity across turns.
  */
final case class RunContext(
    messages: Seq[MessagePayload] = Vector.empty,
    executionId: Option[ExecutionId],
    // Host-selected request routing; retained across refreshed snapshots, never rendered as conversation text.
    cacheKey: Option[CacheKey] = None
) {

  /** Distinct skill and section references carried by successful loads in this snapshot, sorted by canonical reference.
    * Main instructions and sections are independent. This is derived from messages, not the available catalog or a
    * record of loads removed from context; repeated loads remain in messages but appear only once in this summary.
    */
  def loadedSkills: Seq[SkillRef] =
    messages.iterator
      .collect { case MessagePayload.ToolOutput(loaded: SkillLoaded) => loaded.skills.keysIterator }
      .flatten
      .toVector
      .distinct
      .sortBy(_.value)

  def append(message: MessagePayload): RunContext = copy(messages = messages :+ message)

  def appendAll(newMessages: Seq[MessagePayload]): RunContext =
    copy(messages = messages ++ newMessages)
}
