package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.skill.SkillRef

/** Shared loaded-skill summary for message ancestry and the current head of a session. */
private[webharness] object GraphLoadedSkillsView {

  /** Skills loaded on this message's ancestry, not the available server/agent catalog. */
  def loadedSkills(
      message: MessageSnapshot,
      inventory: Map[MessageId, MessageSnapshot]
  ): (List[SkillRef], Boolean) = {
    var next = Option(message)
    var seen = Set.empty[MessageId]
    var refs = Set.empty[SkillRef]
    var complete = true
    while next.nonEmpty do {
      val current = next.get
      if seen.contains(current.id) then {
        complete = false
        next = None
      } else {
        seen += current.id
        refs ++= current.loadedSkills
        next = current.parentId.flatMap { id =>
          val parent = inventory.get(id)
          if parent.isEmpty then complete = false
          parent
        }
      }
    }
    (refs.toList.sortBy(_.value), complete)
  }

  def forHead(
      head: Option[MessageId],
      inventory: Map[MessageId, MessageSnapshot]
  ): (List[SkillRef], Boolean) = head match {
    case None     => (Nil, true)
    case Some(id) => inventory.get(id).fold((List.empty[SkillRef], false))(loadedSkills(_, inventory))
  }

  def apply(summary: Signal[(List[SkillRef], Boolean)]): HtmlElement =
    sectionTag(
      cls := "graph-loaded-skills",
      h3("Loaded skills"),
      child <-- summary.distinct.map { (skills, complete) =>
        div(
          if complete then emptyNode
          else p(cls := "muted", role := "status", "Ancestry is incomplete; this list may be missing earlier loads."),
          if skills.isEmpty then
            p(cls := "muted", if complete then "No skills loaded." else "No loaded skills found in available ancestry.")
          else ul(skills.map(ref => li(code(ref.value))))
        )
      }
    )
}
