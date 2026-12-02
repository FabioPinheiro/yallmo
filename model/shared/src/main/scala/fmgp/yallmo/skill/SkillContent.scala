package fmgp.yallmo.skill

import zio.json.JsonCodec

/** The complete text of one skill's main instructions or one supporting section, not a RAG excerpt. */
opaque type SkillContent = String

object SkillContent {
  def apply(value: String): SkillContent = value

  extension (content: SkillContent) def value: String = content

  given JsonCodec[SkillContent] = JsonCodec.string.transform(SkillContent(_), _.value)
}
