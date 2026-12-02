package fmgp.yallmo.skill

import zio.json.{JsonCodec, JsonFieldDecoder, JsonFieldEncoder}

/** A canonical skill read reference, not a filesystem path. An absent section selects the main instructions. */
final case class SkillRef(name: String, section: Option[String] = None) {

  /** Splitting this representation at its first slash preserves nested section keys unchanged. */
  def value: String = section.fold(name)(key => s"$name/$key")
}

object SkillRef {

  /** Parses `name` or `name/references/nested/section.md` without normalizing the section key. */
  def from(value: String): Either[String, SkillRef] = {
    val split = value.indexOf('/')
    val ref = if split < 0 then SkillRef(value) else SkillRef(value.take(split), Some(value.drop(split + 1)))
    def validSegment(segment: String): Boolean =
      segment.trim.nonEmpty && segment != "." && segment != ".." && !segment.exists(Character.isISOControl)
    Either.cond(
      validSegment(ref.name) && ref.section.forall(_.split("/", -1).forall(validSegment)),
      ref,
      "expected a nonblank skill name and optional nonempty section key"
    )
  }

  given JsonCodec[SkillRef] = JsonCodec.string.transformOrFail(from, _.value)
  given JsonFieldEncoder[SkillRef] = JsonFieldEncoder.string.contramap(_.value)
  given JsonFieldDecoder[SkillRef] = JsonFieldDecoder.string.mapOrFail(from)
}
