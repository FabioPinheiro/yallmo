package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult}
import zio.*
import zio.json.*
import zio.json.ast.Json

/** The portable contract for a built-in function. The advertised schema also applies to direct invocations: missing
  * optional fields are allowed, but explicit nulls, unknown fields and duplicate properties are not. Validation here is
  * independent of the selected machine, filesystem and caller permissions.
  */
final class FunctionContract[A: JsonCodec, B](
    val definition: FunctionToolDefinition,
    val result: B => ExternalFunctionResult,
    validate: A => Either[String, Unit] = (_: A) => Right(()),
    maxArgumentChars: Int = Int.MaxValue
) {
  def encode(arguments: A): String = arguments.toJson

  def decode(json: String): Either[String, A] =
    for {
      _ <- Either.cond(json.length <= maxArgumentChars, (), s"${definition.name.value} arguments are too large")
      obj <- json.fromJson[Json.Obj]
      _ <- FunctionToolDefinition.validateAt(obj, definition.inputSchema, "$")
      args <- obj.as[A]
      _ <- validate(args)
    } yield args

  def invoke[R](
      call: ExternalFunctionCall
  )(run: A => ZIO[R, YallmoError, B]): ZIO[R, YallmoError, ExternalFunctionResult] =
    if call.functionKey != definition.name then
      ZIO.fail(YallmoError.InvalidToolArguments(call.functionKey, s"Expected function ${definition.name.value}"))
    else
      ZIO
        .fromEither(decode(call.argumentsJson))
        .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
        .flatMap(run)
        .map(result)
}

object FunctionContract {
  def text[A: JsonCodec](
      definition: FunctionToolDefinition,
      validate: A => Either[String, Unit],
      maxArgumentChars: Int = Int.MaxValue
  ): FunctionContract[A, String] =
    new FunctionContract[A, String](definition, ExternalFunctionResult(_), validate, maxArgumentChars)

  // A lone UTF-16 surrogate cannot be encoded as UTF-8 without changing the text. Keep this check portable to JS.
  private[tool] def validText(text: String): Boolean = {
    var i = 0
    while i < text.length do {
      val c = text.charAt(i)
      if c.isHighSurrogate then {
        i += 1
        if i == text.length || !text.charAt(i).isLowSurrogate then return false
      } else if c.isLowSurrogate then return false
      i += 1
    }
    true
  }

  private[tool] def validatePath(path: String): Either[String, Unit] =
    Either.cond(
      path.nonEmpty && !path.contains('\u0000') && validText(path),
      (),
      "path must be nonempty UTF-8 and contain no NUL"
    )
}

/** Implementations receive validated arguments, not provider JSON. */
trait TypedAgentFunction[-R, A, B] extends AgentFunction[R] {
  def contract: FunctionContract[A, B]
  final def definition: FunctionToolDefinition = contract.definition
  final def execute(call: ExternalFunctionCall): ZIO[R, YallmoError, ExternalFunctionResult] =
    contract.invoke(call)(run)
  protected def run(arguments: A): ZIO[R, YallmoError, B]
}
