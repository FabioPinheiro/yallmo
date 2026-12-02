package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.skill.SkillRef
import fmgp.yallmo.tool.SkillLoaded

/** Temporary payload snapshot for one turn's provider rendering, not an independent transcript owner. Ordinary
  * execution derives a fresh snapshot from ManagedHistory each turn. Invocation uses only its temporary input.
  */
final case class RunContext(messages: Seq[MessagePayload] = Vector.empty) {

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
