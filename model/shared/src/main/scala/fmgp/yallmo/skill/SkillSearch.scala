package fmgp.yallmo.skill

import zio.Chunk
import zio.json.*
import zio.json.ast.Json

/** Model input; decoding is strict, bounded and normalizes only the query's outer whitespace. */
final case class SkillSearchArguments(query: String, limit: Int = 5)
object SkillSearchArguments {
  given JsonCodec[SkillSearchArguments] = JsonCodec(
    JsonEncoder[Json].contramap(args => Json.Obj("query" -> Json.Str(args.query), "limit" -> Json.Num(args.limit))),
    JsonDecoder[Json].mapOrFail {
      case obj: Json.Obj =>
        val fields = obj.fields.toMap
        for {
          _ <- Either.cond(
            obj.fields.size == fields.size && fields.keySet.subsetOf(Set("query", "limit")),
            (),
            "unknown or duplicate fields"
          )
          query <- fields.get("query") match {
            case Some(Json.Str(value)) => Right(value.trim)
            case _                     => Left("query must be a string")
          }
          limit <- fields.get("limit") match {
            case None                                                                               => Right(5)
            case Some(Json.Num(value)) if BigDecimal(value).isWhole && BigDecimal(value).isValidInt =>
              Right(value.intValue)
            case _ => Left("limit must be an integer")
          }
          _ <- Either.cond(
            query.nonEmpty && query.length <= 1024,
            (),
            "query must contain 1–1024 characters after trimming"
          )
          _ <- Either.cond(limit >= 1 && limit <= 10, (), "limit must be 1–10")
        } yield SkillSearchArguments(query, limit)
      case _ => Left("expected an object")
    }
  )

  def decode(raw: String): Either[String, SkillSearchArguments] =
    if raw.length > 8192 then Left("arguments exceed 8192 characters")
    else
      raw
        .fromJson[SkillSearchArguments]
        .left
        .map(_ =>
          "expected query (nonblank, at most 1024 characters) and optional integer limit (1–10), with no other fields"
        )
}

/** A canonical readSkill reference and an untrusted excerpt, never a path or a permission grant. */
@jsonNoExtraFields
final case class SkillSearchHit(
    name: String,
    section: Option[String] = None,
    chunkId: String,
    score: Double,
    excerpt: String,
    truncated: Boolean = false
) derives JsonCodec {
  def ref: SkillRef = SkillRef(name, section)
}

@jsonNoExtraFields
final case class SkillSearchResult(results: Chunk[SkillSearchHit], truncated: Boolean = false) derives JsonCodec
object SkillSearchResult {
  val empty: SkillSearchResult = SkillSearchResult(Chunk.empty)
}
