package fmgp.yallmo.provider.openai

import fmgp.yallmo.tool.FunctionKey
import fmgp.yallmo.orchestration.config.{ChatGPTConnectionConfig, OAuthCredentialsConfig, ProviderConfig}
import fmgp.yallmo.provider.SandboxProviderHttpClient
import fmgp.yallmo.model.{CacheKey, TurnId, YallmoError}
import fmgp.yallmo.*
import fmgp.yallmo.model.llm.*
import zio.*
import zio.http.*

import java.nio.charset.StandardCharsets
import java.util.Base64

/** Codex Responses connection for a ChatGPT subscription or custom endpoint. */
final class OpenAiCodexClient private (
    client: Client,
    endpoint: URL,
    requestAuth: Task[OpenAiCodexClient.RequestAuth]
) extends LlmProvider {
  import OpenAiCodexClient.*

  override val defaultModel: String = OpenAiCodexConfig.Model

  override def inferenceWithText(
      prompt: String,
      options: ProviderGenerateOptions,
      model: Option[String]
  ): IO[YallmoError, String] =
    generate(prompt, Chunk.empty, options, model).mapError(YallmoError.fromThrowable)

  /** Legacy provider-owned tool execution retained for compatibility; prefer the configured agent/runner path. */
  @deprecated("Use Agent with NativeFunctionAgent so AgentRunner owns tool execution.", "0.2.0")
  override def generateWithTools[R](
      prompt: String,
      tools: Chunk[LlmTool[R]],
      options: ProviderGenerateOptions,
      model: Option[String]
  ): ZIO[R, YallmoError, String] =
    generate(prompt, tools, options, model).mapError(YallmoError.fromThrowable)

  // Compatibility bridge: prompt-only inference supplies no tools; only this bridge may call the deprecated loop.
  @scala.annotation.nowarn("cat=deprecation")
  private def generate[R](
      prompt: String,
      tools: Chunk[LlmTool[R]],
      options: ProviderGenerateOptions,
      model: Option[String]
  ): ZIO[R, Throwable, String] =
    for
      capture <- LlmDebugCapture.captureCallStarted(
        provider = "OpenAI Codex",
        model = model.getOrElse(defaultModel),
        prompt = prompt,
        options = options,
        toolNames = tools.map(_.definition.name.value)
      )
      result <- (
        ZIO.fromEither(options.validate.left.map(YallmoError.InvalidConfig.apply)) *>
          ZIO.fromEither(validateModel(model).left.map(YallmoError.InvalidConfig.apply)) *>
          requestAuth.flatMap { auth =>
            toolLoop(
              auth,
              userInput(prompt),
              tools,
              options,
              model.getOrElse(defaultModel),
              remainingIterations = options.maxToolIterations
            )
          }
      ).tapBoth(
        error => LlmDebugCapture.captureCallFailed(capture, error),
        output => LlmDebugCapture.captureCallSucceeded(capture, output)
      ).onInterrupt(
        LlmDebugCapture.captureCallFailed(capture, InterruptedException("OpenAI Codex generation was interrupted"))
      )
    yield result

  @deprecated("Use Agent with NativeFunctionAgent so AgentRunner owns tool execution.", "0.2.0")
  private def toolLoop[R](
      auth: RequestAuth,
      history: ujson.Arr,
      tools: Chunk[LlmTool[R]],
      options: ProviderGenerateOptions,
      model: String,
      remainingIterations: Int
  ): ZIO[R, Throwable, String] =
    call(auth, history, tools, options, model).flatMap { response =>
      if response.isIncomplete then ZIO.fail(YallmoError.ProtocolFailure("Incomplete OpenAI Codex response"))
      else if response.functionCalls.isEmpty then
        ZIO.fromEither(response.text.toRight(YallmoError.EmptyResponse("OpenAI Codex returned no text response")))
      else if remainingIterations <= 0 then ZIO.fail(YallmoError.ToolLoopLimitExceeded(options.maxToolIterations))
      else
        ZIO.foreach(response.functionCalls)(executeTool(_, tools)).flatMap { results =>
          val nextHistory = ujson.Arr.from(history.value ++ response.output ++ results)
          toolLoop(auth, nextHistory, tools, options, model, remainingIterations - 1)
        }
    }

  @deprecated("Use Agent with NativeFunctionAgent so AgentRunner owns tool execution.", "0.2.0")
  private def executeTool[R](
      call: OpenAiCodexFunctionCall,
      tools: Chunk[LlmTool[R]]
  ): ZIO[R, Throwable, ujson.Obj] =
    tools.find(_.definition.name == call.name) match {
      case None       => ZIO.fail(YallmoError.LlmUnknownTool(call.name))
      case Some(tool) =>
        tool
          .run(LlmToolCall(Some(call.callId), call.name, call.arguments))
          .mapError(error => YallmoError.ToolExecutionFailure(call.name, error))
          .map(result =>
            ujson.Obj("type" -> "function_call_output", "call_id" -> call.callId, "output" -> result.responseJson)
          )
    }

  private def call[R](
      auth: RequestAuth,
      history: ujson.Arr,
      tools: Chunk[LlmTool[R]],
      options: ProviderGenerateOptions,
      model: String
  ): Task[OpenAiCodexResponse] =
    for {
      turnId = TurnId.fresh
      _ <- ZIO.logInfo(
        s"Calling OpenAI Codex model=$model turnId=${TurnId.value(turnId)} historyItems=${history.value.size} tools=${tools.map(_.definition.name).mkString("[", ",", "]")}"
      )
      response <- send(auth, requestBody(history, tools, options, model), turnId)
    } yield response

  /** Completes a provider-native wire request without accepting or returning agent turn types. */
  private[openai] def complete(
      body: ujson.Obj,
      turnId: TurnId,
      inference: Option[fmgp.yallmo.model.InferenceMetadata] = None,
      cacheKey: Option[CacheKey] = None
  ): IO[YallmoError, OpenAiCodexResponse] =
    (for {
      _ <- ZIO.fromEither(validateTurnId(turnId).left.map(YallmoError.InvalidConfig.apply))
      _ <- ZIO.fromEither(validateCacheKey(cacheKey).left.map(YallmoError.InvalidConfig.apply))
      auth <- requestAuth
      response <- send(auth, body, turnId, inference, cacheKey)
    } yield response).mapError(YallmoError.fromThrowable)

  private def send(
      auth: RequestAuth,
      body: ujson.Obj,
      turnId: TurnId,
      inference: Option[fmgp.yallmo.model.InferenceMetadata] = None,
      cacheKey: Option[CacheKey] = None
  ): Task[OpenAiCodexResponse] = {
    val originalBody = ujson.write(body)
    val model = body.obj.get("model").flatMap(_.strOpt).getOrElse(defaultModel)
    val request = Request
      .post(endpoint, Body.fromString(originalBody))
      .addHeader("OpenAI-Beta", "responses=experimental")
      .addHeader("originator", "yallmo")
      .addHeader("User-Agent", "Yallmo")
      .addHeader("Content-Type", "application/json")
      .addHeader("Accept", "text/event-stream")
      .addHeader("x-client-request-id", TurnId.value(turnId))

    // Cache grouping is session-stable; client request tracing follows the independent per-call turn identity.
    val sessionRequest = cacheKey.fold(request)(key => request.addHeader("session-id", key.value))
    val authenticated =
      auth.bearer.fold(sessionRequest)(value => sessionRequest.addHeader("Authorization", s"Bearer $value"))
    val outgoing = auth.account.fold(authenticated)(value => authenticated.addHeader("chatgpt-account-id", value))

    // ZIO HTTP sends a single request; never replay it to a Location from a 3xx response.
    val http = client
      .batched(outgoing)
      .flatMap(response => response.body.asString.map(responseBody => (response.status, responseBody)))
      .mapError {
        case error if isTransportTimeout(error) => YallmoError.ProviderTimedOut("OpenAI Codex")
        case error                              => error
      }
      .timeoutFail(YallmoError.ProviderTimedOut("OpenAI Codex"))(RequestTimeout)

    // Only the HTTP send and full body consumption are timed; local captures/accounting/parsing are not network work.
    LlmProviderPayloadDebug.captureRequest(turnId, "OpenAI Codex", model, body) *>
      http.flatMap { case (status, responseBody) =>
        def capture(reason: String): UIO[Unit] =
          OpenAiCodexDiagnostics.capture(
            turnId,
            model,
            status.code,
            reason,
            responseBody,
            auth.bearer.toSeq ++ auth.account.toSeq
          )
        def decode: IO[YallmoError, OpenAiCodexResponse] =
          if status.isSuccess then
            ZIO
              .fromEither(parseSseResponseDetailed(responseBody))
              .map(_.copy(originalBody = Some(responseBody)))
              .tapError(capture)
              .mapError(_ => YallmoError.ProtocolFailure("Invalid or failed OpenAI Codex response stream"))
          else {
            val message = s"OpenAI Codex returned HTTP ${status.code}"
            val error =
              if status.code == Status.TooManyRequests.code then classifyTooManyRequests(responseBody)
              else YallmoError.HttpFailure(message)
            capture(message) *> ZIO.fail(error)
          }

        val accounting = fmgp.yallmo.provider.OpenAiUsage.sse(responseBody)
        LlmProviderPayloadDebug.captureResponseBody(turnId, "OpenAI Codex", model, responseBody) *>
          accounting.logDiagnostics *> decode.tapError(_ => accounting.logUnstored(inference))
      }
  }

  private def userInput(prompt: String): ujson.Arr =
    ujson.Arr(ujson.Obj("role" -> "user", "content" -> ujson.Arr(ujson.Obj("type" -> "input_text", "text" -> prompt))))
}

object OpenAiCodexClient {
  val CodexResponsesUrl = ChatGPTConnectionConfig.SubscriptionEndpoint
  val RequestTimeout: Duration = 5.minutes

  private final case class RequestAuth(bearer: Option[String], account: Option[String]) {
    override def toString: String = "RequestAuth(<redacted>)"
  }

  def make(credentials: Option[OAuthCredentialsConfig]): ZIO[Client, YallmoError, OpenAiCodexClient] =
    for {
      settings <- ZIO.fromEither(ChatGPTConnectionConfig.resolveSubscription(ProviderConfig.ChatGPT(credentials)))
      client <- ZIO.service[Client]
      outgoing <- ZIO.fromEither(SandboxProviderHttpClient.configure(client, settings.url.encode))
      provider <- make(settings, outgoing, client)
    } yield provider

  /** Builds a connection from resolved settings. Subscription refresh remains lazy and in memory; custom connections
    * never construct subscription credential access.
    */
  private[yallmo] def make(
      settings: ChatGPTConnectionConfig.Resolved,
      inferenceClient: Client,
      oauthClient: Client
  ): UIO[OpenAiCodexClient] = {
    // ZIO HTTP merges client URL and headers into each request. Use only the adapter's URL and headers.
    val clean = inferenceClient.url(URL.empty).setHeaders(Headers.empty)
    val auth = settings match {
      case ChatGPTConnectionConfig.Resolved.Subscription(credentials) =>
        OpenAiCodexAuth.inMemory(credentials).provideEnvironment(ZEnvironment(oauthClient)).map { access =>
          access.validCredentials.flatMap { value =>
            // Only the exact Sandbox sentinel pair bypasses JWT account decoding.
            val token = Some(value.accessToken)
            if OpenAiCodexAuth.isProxyManaged(value) then ZIO.succeed(RequestAuth(token, None))
            else
              ZIO
                .fromEither(accountId(value.accessToken).left.map(YallmoError.AuthenticationFailure.apply))
                .map(account => RequestAuth(token, Some(account)))
          }
        }
      case ChatGPTConnectionConfig.Resolved.Custom(_, bearer) =>
        ZIO.succeed(ZIO.succeed(RequestAuth(bearer, None)))
    }
    auth.map(new OpenAiCodexClient(clean, settings.url, _))
  }

  /** Match exception types, never exception messages (which can include credentials or provider text). */
  private def isTransportTimeout(error: Throwable): Boolean = error match {
    case _: java.net.SocketTimeoutException | _: java.net.http.HttpTimeoutException |
        _: java.util.concurrent.TimeoutException | _: io.netty.handler.timeout.TimeoutException |
        _: io.netty.channel.ConnectTimeoutException =>
      true
    case wrapper: java.util.concurrent.CompletionException =>
      Option(wrapper.getCause).exists(isTransportTimeout)
    case wrapper: java.util.concurrent.ExecutionException =>
      Option(wrapper.getCause).exists(isTransportTimeout)
    case _ => false
  }

  /** Only recognized structured codes/types classify a 429; unknown/malformed bodies remain unclassified. The
    * message-only fallback is limited to OpenAI's standard quota sentence when no code/type is supplied. No
    * provider-supplied values escape into the error, its cause or logs.
    */
  private def classifyTooManyRequests(body: String): YallmoError = {
    val quotaCodes = Set("usage_limit_reached", "insufficient_quota", "billing_hard_limit_reached")
    val fields = scala.util.Try {
      val error = ujson.read(body).obj.get("error").flatMap(_.objOpt)
      def field(name: String): Option[String] = error.flatMap(_.get(name)).flatMap(_.strOpt)
      (field("code"), field("type"), field("message"))
    }.toOption
    fields match {
      case Some((code, kind, message)) =>
        val codes = code.toSeq ++ kind.toSeq
        if codes.exists(quotaCodes.contains) then YallmoError.ProviderQuotaExceeded("OpenAI Codex")
        else if codes.contains("rate_limit_exceeded") then YallmoError.ProviderRateLimited("OpenAI Codex")
        else if codes.isEmpty && message.exists(
            _.startsWith("You exceeded your current quota, please check your plan and billing details.")
          )
        then YallmoError.ProviderQuotaExceeded("OpenAI Codex")
        else YallmoError.ProviderTooManyRequests("OpenAI Codex")
      case None => YallmoError.ProviderTooManyRequests("OpenAI Codex")
    }
  }

  private def validHeaderIdentity(value: String): Boolean =
    value.nonEmpty && value.length <= 512 && value.head != ' ' && value.last != ' ' &&
      value.forall(char => char >= ' ' && char <= '~')

  /** OpenAI's client-request-ID format applies to the per-call TurnId, including IDs decoded by host code. */
  private def validateTurnId(turnId: TurnId): Either[String, Unit] =
    Either.cond(
      validHeaderIdentity(TurnId.value(turnId)),
      (),
      "OpenAI Codex turn ID must be 1–512 printable ASCII characters without leading or trailing spaces"
    )

  /** Preserve the existing conservative provider-local safety policy for exact HTTP session IDs. */
  private def validateCacheKey(cacheKey: Option[CacheKey]): Either[String, Unit] =
    Either.cond(
      cacheKey.forall(key => validHeaderIdentity(key.value)),
      (),
      "OpenAI Codex cache key must be 1–512 printable ASCII characters without leading or trailing spaces"
    )

  private[openai] def requestBody[R](
      history: ujson.Arr,
      tools: Chunk[LlmTool[R]],
      options: ProviderGenerateOptions,
      model: String = OpenAiCodexConfig.Model
  ): ujson.Obj = {
    val body = ujson.Obj(
      "model" -> model,
      "store" -> false,
      "stream" -> true,
      "include" -> ujson.Arr("reasoning.encrypted_content"),
      "instructions" -> options.systemInstruction.filter(_.trim.nonEmpty).getOrElse("You are a helpful assistant."),
      "input" -> history,
      "parallel_tool_calls" -> true
    )
    options.thinkingLevel.foreach(level => body("reasoning") = ujson.Obj("effort" -> thinkingEffort(level)))
    if tools.nonEmpty then body("tools") = ujson.Arr.from(tools.map(tool => toolJson(tool.definition)))
    body
  }

  private def toolJson(definition: LlmToolDefinition): ujson.Obj = {
    val properties = definition.parameters.map { parameter =>
      parameter.name -> ujson.Obj(
        "type" -> schemaType(parameter.schemaType),
        "description" -> parameter.description
      )
    }.toMap
    val required = definition.parameters.filter(_.required).map(_.name)
    val parameters = ujson.Obj("type" -> "object", "properties" -> ujson.Obj.from(properties))
    if required.nonEmpty then parameters("required") = ujson.Arr.from(required)
    ujson.Obj(
      "type" -> "function",
      "name" -> definition.name.value,
      "description" -> definition.description,
      "parameters" -> parameters,
      "strict" -> false
    )
  }

  private[openai] def validateModel(model: String): Either[String, Unit] =
    Either.cond(
      model.trim.nonEmpty,
      (),
      "OpenAI Codex model must not be blank"
    )

  private[openai] def validateModel(model: Option[String]): Either[String, Unit] =
    model.fold[Either[String, Unit]](Right(()))(validateModel)

  private[openai] def accountId(accessToken: String): Either[String, String] =
    scala.util
      .Try {
        val payload =
          accessToken.split("\\.").lift(1).getOrElse(throw IllegalArgumentException("JWT payload is missing"))
        val decoded = new String(Base64.getUrlDecoder.decode(payload), StandardCharsets.UTF_8)
        val json = ujson.read(decoded).obj
        val account = json("https://api.openai.com/auth")("chatgpt_account_id").str
        if account.trim.isEmpty then throw IllegalArgumentException("ChatGPT account id is blank")
        account
      }
      .toEither
      .left
      .map(_ => "OpenAI Codex access token does not contain a ChatGPT account id")

  /** Buffers one SSE turn, preferring the terminal snapshot over provisional items and text deltas. */
  private[openai] def parseSseResponse(body: String): Either[String, OpenAiCodexResponse] =
    parseSseResponseDetailed(body).left.map(_ => "Invalid or failed OpenAI Codex response stream")

  /** Fixed diagnostic reasons only: parser exceptions can contain raw provider payloads. */
  private[openai] def parseSseResponseDetailed(body: String): Either[String, OpenAiCodexResponse] = {
    var failureReason = "Malformed SSE event JSON"
    scala.util
      .Try {
        val events = body
          .replace("\r\n", "\n")
          .split("\n\n")
          .iterator
          .flatMap { frame =>
            val payload = frame.linesIterator
              .collect {
                case line if line.startsWith("data:") => line.drop(5).stripPrefix(" ")
              }
              .mkString("\n")
            Option.when(payload.nonEmpty && payload != "[DONE]")(payload)
          }
          .map { payload =>
            failureReason = "Malformed SSE event JSON"
            ujson.read(payload).obj
          }

        val items = scala.collection.mutable.TreeMap.empty[Int, ujson.Value]
        val deltas = scala.collection.mutable.TreeMap.empty[Int, StringBuilder]
        var terminalResponse: Option[ujson.Obj] = None

        def outputIndex(event: scala.collection.Map[String, ujson.Value], fallback: Int): Int =
          event.get("output_index") match {
            case None        => fallback
            case Some(value) =>
              val index = value.num
              require(index >= 0 && index.isValidInt, "Invalid output index")
              index.toInt
          }

        events.foreach { event =>
          failureReason = "Missing or invalid SSE event type"
          event.get("type").map(_.str).getOrElse(throw IllegalArgumentException("Missing event type")) match {
            case "response.output_text.delta" =>
              failureReason = "Invalid text delta event"
              val index = outputIndex(event, 0)
              deltas.getOrElseUpdate(index, new StringBuilder).append(event("delta").str)
            case "response.output_item.done" =>
              failureReason = "Invalid output item event"
              val item = event("item")
              require(item.obj("type").str.nonEmpty, "Missing output item type")
              val index = outputIndex(event, items.lastOption.fold(0)(_._1 + 1))
              items(index) = item
            case "response.done" | "response.completed" | "response.incomplete" =>
              failureReason = "Invalid terminal response event"
              val response = ujson.Obj.from(event("response").obj)
              val status = response.obj.get("status").map(_.str).getOrElse {
                if event("type").str == "response.incomplete" then "incomplete" else "completed"
              }
              failureReason = "Unsuccessful terminal response status"
              requireSuccessfulStatus(Some(status))
              response("status") = if event("type").str == "response.incomplete" then "incomplete" else status
              terminalResponse = Some(response)
            case "response.failed" =>
              failureReason = "Provider sent response.failed"
              throw IllegalArgumentException("OpenAI Codex response failed")
            case "error" =>
              failureReason = "Provider sent error event"
              throw IllegalArgumentException("OpenAI Codex response failed")
            case _ => ()
          }
        }

        failureReason = "Missing terminal response (empty or truncated stream)"
        val terminal = terminalResponse.getOrElse(throw IllegalArgumentException("Missing terminal response"))
        failureReason = "Invalid terminal response output"
        val output = terminal.obj.get("output") match {
          case Some(value) => value.arr.toVector
          case None        =>
            // Delta-only streams still need canonical assistant items, not just legacy response.text.
            deltas.foreach { case (index, text) =>
              if !items.get(index).exists(item => parseText(item).mkString.nonEmpty) && text.nonEmpty then
                items.get(index) match {
                  case Some(item) if !item.obj.get("type").exists(_.str == "message") =>
                    throw IllegalArgumentException("Conflicting output index")
                  case Some(item) => item("content") = assistantOutput(text.result())("content")
                  case None       => items(index) = assistantOutput(text.result())
                }
            }
            items.values.toVector
        }
        terminal("output") = ujson.Arr.from(output)
        decodeResponse(terminal).copy(usage = fmgp.yallmo.provider.OpenAiUsage.sse(body).usage)
      }
      .toEither
      .left
      .map(_ => failureReason)
  }

  private[openai] def parseResponse(body: String): Either[String, OpenAiCodexResponse] =
    scala.util
      .Try(decodeResponse(ujson.read(body)).copy(usage = fmgp.yallmo.provider.OpenAiUsage.responses(body).usage))
      .toEither
      .left
      .map(_ => "Invalid or failed OpenAI Codex response")

  private def decodeResponse(value: ujson.Value): OpenAiCodexResponse = {
    val root = value.obj
    val metadata = responseMetadata(root)
    requireSuccessfulStatus(metadata._2)
    val output = root.get("output").map(_.arr.toVector).getOrElse(Vector.empty)
    // Validate all item envelopes here, including paths used by the legacy text/tool loop.
    output.foreach { item =>
      val kind = item.obj("type").str
      require(kind.nonEmpty, "Missing output item type")
      if kind == "message" then
        require(item.obj.get("role").forall(_.str == "assistant"), "Non-assistant output message")
    }
    val text = output
      .filterNot(_.obj.get("phase").flatMap(_.strOpt).contains("commentary"))
      .flatMap(parseText)
      .mkString
      .trim match {
      case ""    => None
      case value => Some(value)
    }
    OpenAiCodexResponse(output, output.flatMap(parseFunctionCall), text, metadata._1, metadata._2)
  }

  private def requireSuccessfulStatus(status: Option[String]): Unit =
    require(status.forall(value => value == "completed" || value == "incomplete"), "Unsuccessful response status")

  private def assistantOutput(text: String): ujson.Obj =
    ujson.Obj(
      "type" -> "message",
      "role" -> "assistant",
      "status" -> "completed",
      "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> text))
    )

  private def responseMetadata(
      root: scala.collection.Map[String, ujson.Value]
  ): (Option[String], Option[String]) =
    root.get("id").map(_.str) -> root.get("status").map(_.str)

  private def parseFunctionCall(value: ujson.Value): Option[OpenAiCodexFunctionCall] =
    value.objOpt.flatMap { json =>
      Option.when(json.get("type").flatMap(_.strOpt).contains("function_call")) {
        OpenAiCodexFunctionCall(
          json
            .get("call_id")
            .map(_.str)
            .filter(_.trim.nonEmpty)
            .getOrElse(throw IllegalArgumentException("function call id is missing")),
          json
            .get("name")
            .map(_.str)
            .flatMap(name => FunctionKey.from(name).toOption)
            .getOrElse(throw IllegalArgumentException("function call name is missing")),
          json.get("arguments").map(_.str).getOrElse("{}")
        )
      }
    }

  private def parseText(value: ujson.Value): Vector[String] =
    value.objOpt.toVector.flatMap { message =>
      if !message.get("type").flatMap(_.strOpt).contains("message") then Vector.empty
      else
        message("content").arr.toVector.flatMap { content =>
          val block = content.obj
          if block("type").str == "output_text" then Vector(block("text").str) else Vector.empty
        }
    }

  private def schemaType(value: ToolSchemaType): String = value.toString.toLowerCase

  private[openai] def thinkingEffort(value: ThinkingLevel): String =
    value match {
      case ThinkingLevel.Minimal => "low"
      case other                 => other.toString.toLowerCase(java.util.Locale.ROOT)
    }
}

object OpenAiCodexConfig {
  val Model = "gpt-6.1-sol"
}

private[openai] final case class OpenAiCodexFunctionCall(callId: String, name: FunctionKey, arguments: String)
private[openai] final case class OpenAiCodexResponse(
    output: Vector[ujson.Value],
    functionCalls: Vector[OpenAiCodexFunctionCall],
    text: Option[String],
    responseId: Option[String] = None,
    status: Option[String] = None,
    usage: Option[fmgp.yallmo.model.ModelUsage] = None,
    originalBody: Option[String] = None
) {
  // Even a completed response envelope may contain an unfinished message or function call.
  def isIncomplete: Boolean = status.exists(_.equalsIgnoreCase("incomplete")) || output.exists { item =>
    item.objOpt.flatMap(_.get("status")).flatMap(_.strOpt).exists(_ != "completed")
  }
}
