package fmgp.yallmo.provider

import fmgp.yallmo.model.*
import zio.*
import zio.json.*
import zio.json.ast.Json

/** Lossless accounting parser, deliberately independent of ujson's Double numbers and output/status validation. */
private[yallmo] object OpenAiUsage {
  final case class Parsed(usage: Option[ModelUsage], diagnostics: Vector[String]) {
    def logDiagnostics: UIO[Unit] =
      ZIO.foreachDiscard(diagnostics)(field => ZIO.logWarning(s"Invalid or inconsistent model usage field=$field"))
    def logUnstored(inference: Option[InferenceMetadata]): UIO[Unit] =
      inference match {
        case Some(value) => InferenceMetadata.logUnstored(Some(value.copy(usage = usage)))
        case None => ZIO.when(usage.nonEmpty)(ZIO.logWarning(s"Model response not stored usage=${usage.toJson}")).unit
      }
  }

  def chat(body: String): Parsed = parse(body, chat = true)
  def responses(body: String): Parsed = parse(body, chat = false)

  /** Last terminal snapshot wins, even for failed status. Never accumulate provisional/delta usage. */
  def sse(body: String): Parsed = {
    val terminal = body
      .replace("\r\n", "\n")
      .split("\n\n")
      .iterator
      .flatMap { frame =>
        val payload = frame.linesIterator
          .collect {
            case line if line.startsWith("data:") => line.drop(5).stripPrefix(" ")
          }
          .mkString("\n")
        payload.fromJson[Json].toOption.flatMap { event =>
          field(event, "type") match {
            case Some(Json.Str("response.done" | "response.completed" | "response.incomplete" | "response.failed")) =>
              field(event, "response")
            case _ => None
          }
        }
      }
      .toVector
      .lastOption
    if terminal.isEmpty && body.trim.startsWith("{") then responses(body)
    else normalize(terminal.flatMap(field(_, "usage")), chat = false)
  }

  private def field(value: Json, name: String): Option[Json] = value.asObject.flatMap(_.get(name))
  private def parse(body: String, chat: Boolean): Parsed =
    normalize(body.fromJson[Json].toOption.flatMap(field(_, "usage")), chat)

  private def normalize(value: Option[Json], chat: Boolean): Parsed = {
    val diagnostics = Vector.newBuilder[String]
    def at(path: String*): Option[Json] = path.foldLeft(value)((current, name) => current.flatMap(field(_, name)))
    def count(path: String*): Option[Long] = at(path*) match {
      case None | Some(Json.Null) => None
      case Some(Json.Num(number)) =>
        try {
          val result = number.longValueExact()
          if result >= 0 then Some(result)
          else { diagnostics += path.mkString("."); None }
        } catch { case _: ArithmeticException => diagnostics += path.mkString("."); None }
      case _ => diagnostics += path.mkString("."); None
    }
    def subset(name: String, child: Option[Long], parent: Option[Long]): Option[Long] =
      if child.exists(c => parent.exists(c > _)) then { diagnostics += name; None }
      else child
    value match {
      case None | Some(Json.Null) => ()
      case Some(_: Json.Obj)      => ()
      case _                      => diagnostics += "usage"
    }
    val in = if chat then "prompt_tokens" else "input_tokens"
    val out = if chat then "completion_tokens" else "output_tokens"
    val details = s"${in}_details"
    val outputDetails = s"${out}_details"
    for path <- Vector(Vector(details), Vector(outputDetails), Vector(details, "cache_write_tokens_details")) do
      at(path*) match {
        case None | Some(Json.Null) | Some(_: Json.Obj) => ()
        case _                                          => diagnostics += path.mkString(".")
      }
    val input = count(in)
    val output = count(out)
    val cached = subset(s"$details.cached_tokens", count(details, "cached_tokens"), input)
    val rawWrites = count(details, "cache_write_tokens")
    // If reads are unknown, only the inclusive input bound can be checked; do not treat missing reads as zero.
    val writeBound = input.zip(cached).map((i, c) => i - c).orElse(input)
    val writes = subset(s"$details.cache_write_tokens", rawWrites, writeBound)
    val tierParent = writes.orElse(writeBound)
    val tier30 = subset("ttl_30m_tokens", count(details, "cache_write_tokens_details", "ttl_30m_tokens"), tierParent)
    val tier12 = subset("ttl_12h_tokens", count(details, "cache_write_tokens_details", "ttl_12h_tokens"), tierParent)
    val tiersInvalid = tierParent.exists(p => tier30.zip(tier12).exists((a, b) => BigInt(a) + BigInt(b) > BigInt(p)))
    if tiersInvalid then diagnostics += "cache_write_tokens_details"
    val reasoning = subset(s"$outputDetails.reasoning_tokens", count(outputDetails, "reasoning_tokens"), output)
    val total = count("total_tokens")
    if total.exists(t => input.zip(output).exists((i, o) => BigInt(i) + BigInt(o) != BigInt(t))) then
      diagnostics += "total_tokens"
    val usage = ModelUsage(
      input,
      cached,
      output,
      writes,
      if tiersInvalid then None else tier30,
      if tiersInvalid then None else tier12,
      reasoning,
      total
    )
    Parsed(Option.when(usage != ModelUsage())(usage), diagnostics.result())
  }
}
