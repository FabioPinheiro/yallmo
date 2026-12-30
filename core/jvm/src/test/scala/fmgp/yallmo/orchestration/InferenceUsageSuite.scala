package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{JsonSchema, ProviderContinuation}
import fmgp.yallmo.orchestration.config.{Config as AppConfig, *}
import fmgp.yallmo.orchestration.storage.{StorageFS, StorageInMemory}
import fmgp.yallmo.provider.openai.OpenAiCodexAuth
import fmgp.yallmo.tool.*
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import zio.*
import zio.http.*

final class InferenceUsageSuite extends FunSuite {
  private val user = AgentId("human")
  private val agent = AgentId("native")
  private val connection = ProviderId.unsafe("configured-connection")
  private val session = SessionId.unsafe("main")
  private val expected = ModelUsage(Some(24576L), Some(12288L), Some(500L))
  private val probeKey = FunctionKey.unsafe("probe")
  private val probe = new AgentFunction[RunContext] {
    val definition = FunctionToolDefinition(probeKey, "Probe", JsonSchema.ObjectSchema(Map.empty))
    def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("tool result"))
  }
  private val tool = ToolDefinition(ToolKey.unsafe("probe-tool"), Set(probe.definition))

  for backend <- List("chat", "responses") do {
    test(s"$backend: request turn identity is shared by inference metadata and debug request/response files") {
      withRoot { root =>
        run {
          val executionId = ExecutionId.fresh
          val request = fmgp.yallmo.model.llm.AgentTurnRequest(
            "fixture-model",
            Seq(MessagePayload.User("hello"), MessagePayload.Instructions("System")),
            executionId = Some(executionId)
          )
          for {
            wire <- Ref.make(Vector.empty[String])
            client = fakeClient(httpRequest =>
              httpRequest.body.asString.flatMap(body => wire.update(_ :+ body)).as(Response.text(reply(backend)))
            )
            catalog <- configured(backend, client)
            resolved <- catalog.resolve(agent)
            captured <- fmgp.yallmo.LlmDebugCapture.withDirectory(root) {
              fmgp.yallmo.LlmProviderPayloadDebug.withRequestCapture(resolved.adapter.turn(request))
            }
            (response, path) = captured
            bodies <- wire.get
          } yield {
            val id = TurnId.value(request.turnId)
            val requestPath = root.resolve(s"$id-request.json")
            val responsePath = root.resolve(s"$id-response.json")
            assertEquals(response.inference.map(_.turnId), Some(request.turnId))
            assertEquals(response.inference.map(_.executionId), Some(executionId))
            assertEquals(path, Some(requestPath))
            assertEquals(ujson.read(Files.readString(requestPath))("turnId").str, id)
            assertEquals(ujson.read(Files.readString(responsePath))("turnId").str, id)
            assert(bodies.forall(body => !body.contains(id) && !body.contains("turnId") && !body.contains("requestId")))
          }
        }
      }
    }

    test(
      s"$backend: configured native session, branch and invocation persist usage after restart with request-local identities"
    ) {
      withRoot { root =>
        run {
          for {
            calls <- Ref.make(0)
            wire <- Ref.make(Vector.empty[String])
            clientIds <- Ref.make(Vector.empty[Option[String]])
            client = fakeClient(request =>
              request.body.asString.flatMap { body =>
                ZIO.attempt {
                  val key = ujson.read(body).obj.get("prompt_cache_key").map(_.str)
                  assertEquals(request.headers.get("session-id"), key)
                  assertEquals(request.headers.get("x-client-request-id").nonEmpty, backend == "responses")
                } *> wire.update(_ :+ body) *> clientIds.update(_ :+ request.headers.get("x-client-request-id"))
              } *> calls.update(_ + 1).as(Response.text(reply(backend)))
            )
            catalog <- configured(backend, client)
            resolved <- catalog.resolve(agent)
            cached <- catalog.resolve(agent)
            _ <- catalog.registerUser(user)
            storage <- StorageFS.open(root)
            orchestrator <- OrchestratorLive.make(storage, catalog)
            _ <- orchestrator.createSession(session, Seq(user))
            execution = AgentRunner.execution(resolved)
            first <- orchestrator.submit(session, user, AgentTask("first"), execution)
            second <- orchestrator.submit(session, user, AgentTask("second"), execution)
            branch <- orchestrator.submitBranch(first.session.messages.head.id, user, AgentTask("branch"), execution)
            input = Message(MessageData(user, None, Instant.EPOCH, MessagePayload.User("invoke"))).copy(
              inference = Some(
                InferenceMetadata(
                  TurnId.fresh,
                  ExecutionId.fresh,
                  None,
                  "untrusted",
                  Some(ModelUsage(inputTokens = Some(999L)))
                )
              )
            )
            invoked <- orchestrator.invoke(input, AgentRunner.invocation(resolved))
            restarted <- StorageFS.open(root)
            messages <- restarted.listMessages
            loaded <- restarted.loadSession(session)
            count <- calls.get
            bodies <- wire.get
            headerIds <- clientIds.get
            replay <- restarted.putMessage(invoked.copy(inference = None))
            replaced <- restarted.putMessage(
              invoked.copy(inference = invoked.inference.map(_.copy(turnId = TurnId.fresh)))
            )
            rebased <- orchestrator.rebase(input.id, invoked.id, None)
            afterReplay <- StorageFS.open(root)
            preserved <- afterReplay.getMessage(invoked.id)
          } yield {
            assert(resolved eq cached)
            assertEquals(count, 4)
            val keys = bodies.map(body => ujson.read(body).obj.get("prompt_cache_key").map(_.str))
            assertEquals(
              keys,
              if backend == "responses" then Vector(Some(session.value), Some(session.value), None, None)
              else Vector.fill(4)(None)
            )
            assert(
              bodies.forall(body => !body.contains("prompt_cache_retention") && !body.contains("prompt_cache_options"))
            )
            val owners = messages.flatMap(_.inference)
            assertEquals(owners.size, 4)
            if backend == "responses" then {
              assertEquals(headerIds.flatten.toSet, owners.map(i => TurnId.value(i.turnId)).toSet)
              assertEquals(headerIds.flatten.distinct.size, 4)
            } else assertEquals(headerIds, Vector.fill(4)(None))
            assertEquals(owners.map(_.turnId).distinct.size, 4)
            assertEquals(owners.map(_.executionId).distinct.size, 4)
            assert(owners.forall(_.providerId.contains(connection)))
            assert(owners.forall(_.usage.contains(expected)))
            assertEquals(loaded.messages, second.session.messages)
            assertEquals(branch.newMessages.flatMap(_.inference).size, 1)
            assertEquals(invoked.inference.flatMap(_.usage), Some(expected))
            assertEquals(replay.inference, invoked.inference)
            assertEquals(replaced.inference, invoked.inference)
            assertEquals(preserved.flatMap(_.inference), invoked.inference)
            assertEquals(rebased.last.inference, invoked.inference)
            assert(messages.filter(_.payload.isInstanceOf[MessagePayload.User]).forall(_.inference.isEmpty))
            assert(
              bodies.forall(body =>
                !body.contains("executionId") && !body.contains("turnId") && !body.contains("configured-connection")
              )
            )
            val records = Files.readString(root.resolve("objects.jsonl")).linesIterator.toVector
            assert(records.exists(line => line.contains("\"inference\"") && line.contains("24576")))
            assert(messages.forall(message => message.id == MessageId.from(message.data)))
          }
        }
      }
    }

    for withText <- List(false, true) do
      test(s"$backend: ${
          if withText then "multi-output" else "function-call-only"
        } response has one owner; tool-only invocation has none") {
        run {
          for {
            calls <- Ref.make(0)
            wire <- Ref.make(Vector.empty[String])
            client = fakeClient(request =>
              request.body.asString.flatMap(body => wire.update(_ :+ body)) *>
                calls
                  .updateAndGet(_ + 1)
                  .map(n => Response.text(reply(backend, toolCall = n == 1, withText = withText)))
            )
            catalog <- configured(backend, client, tools = true)
            _ <- catalog.registerUser(user)
            storage <- StorageInMemory.make
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            _ <- orchestrator.createSession(session, Seq(user))
            turn <- orchestrator.submit(session, user, AgentTask("use probe"), AgentRunner.execution(resolved))
            input = Message(
              MessageData(
                user,
                None,
                Instant.EPOCH,
                MessagePayload.ToolCall(
                  FunctionCall(FunctionCallId.unsafe("manual"), probeKey, "{}", workspace = WorkspaceContext.Here)
                )
              )
            )
            manual <- orchestrator.invoke(input, AgentRunner.invocation(resolved))
            count <- calls.get
            bodies <- wire.get
          } yield {
            val keys = bodies.map(body => ujson.read(body).obj.get("prompt_cache_key").map(_.str))
            assertEquals(
              keys,
              if backend == "responses" then Vector.fill(2)(Some(session.value)) else Vector.fill(2)(None)
            )
            val messages = turn.session.messages
            val owners = messages.filter(_.inference.nonEmpty)
            assertEquals(count, 2)
            assertEquals(owners.size, 2)
            assertEquals(owners.map(_.inference.get.executionId).distinct.size, 1)
            assertEquals(owners.map(_.inference.get.turnId).distinct.size, 2)
            if backend == "responses" then assert(owners.head.payload.isInstanceOf[MessagePayload.Reasoning])
            else if withText then assert(owners.head.payload.isInstanceOf[MessagePayload.Assistant])
            else assert(owners.head.payload.isInstanceOf[MessagePayload.ToolCall])
            assert(messages.filter(_.payload.isInstanceOf[MessagePayload.ToolOutput]).forall(_.inference.isEmpty))
            assertEquals(manual.inference, None)
          }
        }
      }

    test(s"$backend: absent usage preserves a valid answer with unknown, not zero, counters") {
      run {
        val raw = reply(backend)
        val noUsage = if backend == "chat" then {
          val json = ujson.read(raw)
          json.obj.remove("usage")
          ujson.write(json)
        } else {
          val json = ujson.read(raw.stripPrefix("data: ").trim)
          json("response").obj.remove("usage")
          "data: " + ujson.write(json) + "\n\n"
        }
        for {
          catalog <- configured(backend, fakeClient(_ => ZIO.succeed(Response.text(noUsage))))
          resolved <- catalog.resolve(agent)
          result <- AgentRunner.invocation(resolved).invoke(MessagePayload.User("hello"))
        } yield {
          assertEquals(result.payload, MessagePayload.Assistant("done"))
          assert(result.inference.nonEmpty)
          assertEquals(result.inference.flatMap(_.usage), None)
        }
      }
    }

    test(s"$backend: concurrent executions through one cached adapter keep identities request-local") {
      run {
        for {
          arrived <- Ref.make(0)
          both <- Promise.make[Nothing, Unit]
          client = fakeClient(_ =>
            arrived.updateAndGet(_ + 1).flatMap(n => both.succeed(()).when(n == 2)) *>
              both.await.as(Response.text(reply(backend)))
          )
          catalog <- configured(backend, client)
          resolved <- catalog.resolve(agent)
          invocation = AgentRunner.invocation(resolved)
          results <- ZIO.foreachPar(List("first", "second"))(text => invocation.invoke(MessagePayload.User(text)))
        } yield {
          val metadata = results.flatMap(_.inference)
          assertEquals(metadata.size, 2)
          assertEquals(metadata.map(_.turnId).distinct.size, 2)
          assertEquals(metadata.map(_.executionId).distinct.size, 2)
          assert(metadata.forall(_.usage.contains(expected)))
        }
      }
    }

    test(s"$backend: concurrent sessions, renamed/rebased history, forks and restart retain their exact session keys") {
      withRoot { root =>
        run {
          for {
            wire <- Ref.make(Vector.empty[ujson.Value])
            clientIds <- Ref.make(Vector.empty[Option[String]])
            both <- Promise.make[Nothing, Unit]
            client = fakeClient(request =>
              request.body.asString
                .flatMap { body =>
                  val json = ujson.read(body)
                  ZIO.attempt {
                    val key = json.obj.get("prompt_cache_key").map(_.str)
                    assertEquals(request.headers.get("session-id"), key)
                    assertEquals(request.headers.get("x-client-request-id").nonEmpty, backend == "responses")
                  } *> clientIds.update(_ :+ request.headers.get("x-client-request-id")) *> wire.updateAndGet(_ :+ json)
                }
                .flatMap(seen => both.succeed(()).when(seen.size == 2) *> both.await)
                .as(Response.text(reply(backend)))
            )
            catalog <- configured(backend, client)
            _ <- catalog.registerUser(user)
            resolved <- catalog.resolve(agent)
            storage <- StorageFS.open(root)
            orchestrator <- OrchestratorLive.make(storage, catalog)
            other = SessionId.unsafe("other-session")
            fork = SessionId.unsafe("fork-session")
            _ <- orchestrator.createSession(session, Seq(user))
            _ <- orchestrator.createSession(other, Seq(user))
            execution = AgentRunner.execution(resolved)
            _ <- ZIO.foreachPar(List(session, other))(id =>
              orchestrator.submit(id, user, AgentTask("initial-" + id.value), execution)
            )
            forkPoint <- storage.loadSession(session)
            _ <- storage.fork(forkPoint.messages.last.id, fork)
            _ <- orchestrator.submit(fork, user, AgentTask("fork"), execution)
            saved <- storage.loadSession(session)
            _ <- orchestrator.updateSessionInfo(
              session,
              saved.meta.fold(0L)(_.revision),
              Some(SessionInfo(title = Some("renamed")))
            )
            _ <- orchestrator.moveSessionHead(session, saved.messages.lastOption.map(_.id), saved.messages.head.id)
            _ <- orchestrator.submit(session, user, AgentTask("after-head-move"), execution)
            restarted <- StorageFS.open(root)
            resumed <- OrchestratorLive.make(restarted, catalog)
            _ <- resumed.submit(session, user, AgentTask("after-restart"), execution)
            bodies <- wire.get
            headerIds <- clientIds.get
          } yield {
            val keys = bodies.map(_.obj.get("prompt_cache_key").map(_.str))
            if backend == "responses" then {
              assertEquals(headerIds.flatten.distinct.size, 5)
              assertEquals(keys.take(2).toSet, Set[Option[String]](Some(session.value), Some(other.value)))
              assertEquals(keys.drop(2), Vector(Some(fork.value), Some(session.value), Some(session.value)))
            } else {
              assertEquals(keys, Vector.fill(5)(None))
              assertEquals(headerIds, Vector.fill(5)(None))
            }
          }
        }
      }
    }

    for failure <- List("publication", "object") do
      test(s"$backend: $failure failure never retries inference; independently stored metadata remains inspectable") {
        withRoot { root =>
          run {
            for {
              calls <- Ref.make(0)
              client = fakeClient(_ => calls.update(_ + 1).as(Response.text(reply(backend))))
              catalog <- configured(backend, client)
              _ <- catalog.registerUser(user)
              underlying <- StorageFS.open(root)
              storage = new StorageProbe(underlying) {
                override def putMessage(message: Message) =
                  if failure == "object" && message.inference.nonEmpty then
                    ZIO.fail(YallmoError.InvalidConfig("injected object failure"))
                  else super.putMessage(message)
                override def compareAndSetSessionHead(id: SessionId, old: Option[MessageId], head: Option[MessageId]) =
                  if failure == "publication" then ZIO.fail(YallmoError.InvalidConfig("injected publication failure"))
                  else super.compareAndSetSessionHead(id, old, head)
              }
              orchestrator <- OrchestratorLive.make(storage, catalog)
              resolved <- catalog.resolve(agent)
              _ <- orchestrator.createSession(session, Seq(user))
              _ <- orchestrator.submit(session, user, AgentTask("test"), AgentRunner.execution(resolved))
              restarted <- StorageFS.open(root)
              inventory <- restarted.listMessages
              count <- calls.get
            } yield {
              assertEquals(count, 1)
              val usage = inventory.flatMap(_.inference).flatMap(_.usage)
              assertEquals(usage, if failure == "publication" then Chunk(expected) else Chunk.empty)
            }
          }
        }
      }

    test(s"$backend: rejected single-message tool decision logs usage without executing a continuation") {
      val logs = new CopyOnWriteArrayList[String]()
      run(withLogs(logs) {
        for {
          calls <- Ref.make(0)
          catalog <- configured(
            backend,
            fakeClient(_ => calls.update(_ + 1).as(Response.text(reply(backend, toolCall = true)))),
            tools = true
          )
          resolved <- catalog.resolve(agent)
          result <- AgentRunner.invocation(resolved).invoke(MessagePayload.User("test")).either
          count <- calls.get
        } yield {
          assert(result.isLeft)
          assertEquals(count, 1)
          assert(logs.asScala.exists(line => line.contains("Model response not stored") && line.contains("24576")))
        }
      })
    }

    for rejection <- List("wire", "empty", "output") do
      test(
        s"$backend: $rejection rejected response logs only known normalized usage and correlation, with no retry or fake message"
      ) {
        val logs = new CopyOnWriteArrayList[String]()
        run(withLogs(logs) {
          for {
            calls <- Ref.make(0)
            response =
              if rejection == "wire" then reply(backend, rejected = true)
              else if rejection == "empty" then reply(backend).replace("done", "")
              else if backend == "chat" then {
                val json = ujson.read(reply(backend))
                json("choices")(0)("message") = ujson.Bool(false)
                ujson.write(json)
              } else {
                val json = ujson.read(reply(backend).stripPrefix("data: ").trim)
                json("response")("output") = ujson.Str("PRIVATE_OUTPUT")
                "data: " + ujson.write(json) + "\n\n"
              }
            client = fakeClient(_ => calls.update(_ + 1).as(Response.text(response)))
            catalog <- configured(backend, client)
            _ <- catalog.registerUser(user)
            storage <- StorageInMemory.make
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            _ <- orchestrator.createSession(session, Seq(user))
            result <- orchestrator
              .submit(session, user, AgentTask("PRIVATE_PROMPT"), AgentRunner.execution(resolved))
              .either
            messages <- storage.listMessages
            count <- calls.get
          } yield {
            assert(result.isLeft)
            assertEquals(count, 1)
            assertEquals(messages.size, 1)
            assert(messages.forall(_.inference.isEmpty))
            val accounting = logs.asScala.filter(_.contains("Model response not stored")).mkString("\n")
            assert(accounting.contains("24576"))
            assert(accounting.contains("12288"))
            assert(accounting.contains("500"))
            assert(accounting.contains("turnId="))
            assert(accounting.contains("executionId="))
            assert(!accounting.contains("PRIVATE_PROMPT"))
            assert(!accounting.contains("PRIVATE_OUTPUT"))
          }
        })
      }
  }

  for storageBackend <- List("memory", "filesystem"); omitInference <- List(false, true) do
    test(s"$storageBackend: orchestration replays an inference-bearing input with omitted inference=$omitInference") {
      withRoot { root =>
        run {
          for {
            calls <- Ref.make(0)
            client = fakeClient(_ => calls.update(_ + 1).as(Response.text(reply("chat"))))
            catalog <- configured("chat", client)
            _ <- catalog.registerUser(user)
            storage <- if storageBackend == "filesystem" then StorageFS.open(root) else StorageInMemory.make
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            invocation = AgentRunner.invocation(resolved)
            input = Message(MessageData(user, None, Instant.EPOCH, MessagePayload.User("first invocation")))
            original <- orchestrator.invoke(input, invocation)
            subscriber <- orchestrator.events.subscribe
            replayed <- orchestrator.invoke(
              if omitInference then original.copy(inference = None) else original,
              invocation
            )
            observations <- ZIO.collectAll(List.fill(4)(subscriber.take)).ensuring(subscriber.close)
            reopened <- if storageBackend == "filesystem" then StorageFS.open(root) else ZIO.succeed(storage)
            retained <- reopened.getMessage(original.id)
            count <- calls.get
          } yield {
            assertEquals(count, 2)
            assert(original.inference.nonEmpty)
            assertEquals(retained, Some(original))
            assertEquals(replayed.parentId, Some(original.id))
            assertEquals(replayed.inference.flatMap(_.usage), Some(expected))
            assert(replayed.inference.map(_.turnId) != original.inference.map(_.turnId))
            val observedOriginal = observations.flatMap(_.change match {
              case EventUpdate.Pending(_, messages)                   => messages.filter(_.id == original.id)
              case EventUpdate.Confirmed(_, messages, _)              => messages.filter(_.id == original.id)
              case _: EventUpdate.Uncertain | _: EventUpdate.Activity => Seq.empty
            })
            assertEquals(observedOriginal, List.fill(2)(EventMessage.from(original)))
          }
        }
      }
    }

  for storageBackend <- List("memory", "filesystem") do
    test(
      s"$storageBackend: failure of the first generated reasoning owner logs known usage without storing later text"
    ) {
      val logs = new CopyOnWriteArrayList[String]()
      withRoot { root =>
        run(withLogs(logs) {
          val response = ujson.read(reply("responses").stripPrefix("data: ").trim)
          response("response")("output") = ujson.Arr.from(
            Vector(ujson.Obj("type" -> "reasoning", "encrypted_content" -> "PRIVATE_REASONING")) ++
              response("response")("output").arr.toVector
          )
          for {
            calls <- Ref.make(0)
            attempts <- Ref.make(Vector.empty[Message])
            client = fakeClient(_ => calls.update(_ + 1).as(Response.text("data: " + ujson.write(response) + "\n\n")))
            catalog <- configured("responses", client)
            _ <- catalog.registerUser(user)
            underlying <- if storageBackend == "filesystem" then StorageFS.open(root) else StorageInMemory.make
            storage = new StorageProbe(underlying) {
              override def putMessage(message: Message) = attempts.update(_ :+ message) *>
                (if message.payload.isInstanceOf[MessagePayload.Reasoning] then
                   ZIO.fail(YallmoError.InvalidConfig("injected first-owner failure"))
                 else super.putMessage(message))
            }
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            _ <- orchestrator.createSession(session, Seq(user))
            result <- orchestrator.submit(session, user, AgentTask("PRIVATE_PROMPT"), AgentRunner.execution(resolved))
            tried <- attempts.get
            count <- calls.get
            reopened <- if storageBackend == "filesystem" then StorageFS.open(root) else ZIO.succeed(underlying)
            inventory <- reopened.listMessages
          } yield {
            assertEquals(result.result.text, "done")
            assertEquals(count, 1)
            assert(tried.nonEmpty)
            assert(
              tried.forall(message =>
                message.payload
                  .isInstanceOf[MessagePayload.Reasoning] && message.inference.flatMap(_.usage).contains(expected)
              )
            )
            assertEquals(inventory.size, 1)
            assert(inventory.forall(_.inference.isEmpty))
            val accounting = logs.asScala.filter(_.contains("Model response not stored")).toVector
            assert(accounting.nonEmpty)
            val known = accounting.mkString("\n")
            List("24576", "12288", "500", "turnId=", "executionId=").foreach(value => assert(known.contains(value)))
            List("PRIVATE_PROMPT", "PRIVATE_REASONING", "done").foreach(value => assert(!known.contains(value)))
          }
        })
      }
    }

  for storageBackend <- List("memory", "filesystem") do
    test(s"$storageBackend: failed tool-result persistence logs the later unattempted first-message owner safely") {
      val logs = new CopyOnWriteArrayList[String]()
      withRoot { root =>
        run(withLogs(logs) {
          for {
            calls <- Ref.make(0)
            attempts <- Ref.make(Vector.empty[Message])
            client = fakeClient(_ =>
              calls.updateAndGet(_ + 1).map(n => Response.text(reply("responses", toolCall = n == 1)))
            )
            catalog <- configured("responses", client, tools = true)
            _ <- catalog.registerUser(user)
            underlying <- if storageBackend == "filesystem" then StorageFS.open(root) else StorageInMemory.make
            storage = new StorageProbe(underlying) {
              override def putMessage(message: Message) = attempts.update(_ :+ message) *>
                (if message.payload.isInstanceOf[MessagePayload.ToolOutput] then
                   ZIO.fail(YallmoError.InvalidConfig("injected tool-result persistence failure"))
                 else super.putMessage(message))
            }
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            _ <- orchestrator.createSession(session, Seq(user))
            result <- orchestrator.submit(session, user, AgentTask("PRIVATE_PROMPT"), AgentRunner.execution(resolved))
            tried <- attempts.get
            count <- calls.get
            reopened <- if storageBackend == "filesystem" then StorageFS.open(root) else ZIO.succeed(underlying)
            inventory <- reopened.listMessages
          } yield {
            assertEquals(count, 2)
            assertEquals(result.result.text, "done")
            assertEquals(inventory.size, 3) // accepted user, first response's reasoning owner and call
            assertEquals(inventory.flatMap(_.inference).size, 1)
            assert(!tried.exists(_.payload.isInstanceOf[MessagePayload.Assistant]))
            assert(tried.exists(_.payload.isInstanceOf[MessagePayload.ToolOutput]))
            val accounting = logs.asScala.filter(_.contains("Model response not stored")).toVector
            assertEquals(accounting.size, 1) // second response was never attempted, completion reports its owner
            val known = accounting.head
            List("24576", "12288", "500", "turnId=", "executionId=").foreach(value => assert(known.contains(value)))
            List("PRIVATE_PROMPT", "PRIVATE_OUTPUT", "done", "tool result").foreach(value =>
              assert(!known.contains(value))
            )
            assert(!known.contains(TurnId.value(inventory.flatMap(_.inference).head.turnId)))
          }
        })
      }
    }

  private val orderingReasoning = MessagePayload.Reasoning(
    Some("checking"),
    ProviderContinuation(
      fmgp.yallmo.model.llm.ProviderId.unsafe("openai-codex-responses"),
      Some("rs-order"),
      "opaque-order"
    )
  )
  private val orderingCall1 = FunctionCall(
    FunctionCallId.unsafe("order-1"),
    probeKey,
    "{}",
    Some("fc-order-1"),
    workspace = WorkspaceContext.Here
  )
  private val orderingCall2 = FunctionCall(
    FunctionCallId.unsafe("order-2"),
    probeKey,
    "{ }",
    Some("fc-order-2"),
    workspace = WorkspaceContext.Here
  )
  private val orderingFinal = Seq(orderingReasoning, MessagePayload.Assistant("finished"))

  for (label, output) <- List(
      "reasoning then assistant" -> Seq(orderingReasoning, MessagePayload.Assistant("one")),
      "assistant then reasoning" -> Seq(MessagePayload.Assistant("one"), orderingReasoning),
      "repeated interleaved text and reasoning" -> Seq(
        MessagePayload.Assistant("one"),
        orderingReasoning,
        MessagePayload.Assistant("two"),
        orderingReasoning,
        MessagePayload.Assistant("three")
      ),
      "function call only" -> Seq(MessagePayload.ToolCall(orderingCall1)),
      "text call text reasoning call" -> Seq(
        MessagePayload.Assistant("one"),
        MessagePayload.ToolCall(orderingCall1),
        MessagePayload.Assistant("two"),
        orderingReasoning,
        MessagePayload.ToolCall(orderingCall2)
      )
    )
  do
    test(s"configured responses preserves $label through execution, next request and filesystem restart") {
      withRoot { root =>
        run {
          for {
            requests <- Ref.make(Vector.empty[ujson.Value])
            executed <- Ref.make(Vector.empty[ExternalFunctionCall])
            client = fakeClient(request =>
              request.body.asString.flatMap(body =>
                requests
                  .updateAndGet(_ :+ ujson.read(body))
                  .map(seen => Response.text(orderedReply(if seen.size == 1 then output else orderingFinal)))
              )
            )
            countingProbe = new AgentFunction[RunContext] {
              val definition = probe.definition
              def execute(call: ExternalFunctionCall) =
                executed.update(_ :+ call).as(ExternalFunctionResult("tool result"))
            }
            catalog <- configured("responses", client, tools = true, probeOverride = Some(countingProbe))
            _ <- catalog.registerUser(user)
            storage <- StorageFS.open(root)
            orchestrator <- OrchestratorLive.make(storage, catalog)
            resolved <- catalog.resolve(agent)
            _ <- orchestrator.createSession(session, Seq(user))
            first <- orchestrator.submit(session, user, AgentTask("first"), AgentRunner.execution(resolved))
            restarted <- StorageFS.open(root)
            restored <- restarted.loadSession(session)
            resumed <- OrchestratorLive.make(restarted, catalog)
            second <- resumed.submit(session, user, AgentTask("second"), AgentRunner.execution(resolved))
            reopened <- StorageFS.open(root)
            stored <- reopened.loadSession(session)
            seen <- requests.get
            invocations <- executed.get
          } yield {
            val calls = output.collect { case MessagePayload.ToolCall(call) => call }
            val results =
              calls.map(call =>
                MessagePayload.ToolOutput(
                  FunctionGenericOutput(call.id, call.name, "tool result", workspace = WorkspaceContext.Here)
                )
              )
            val firstPayloads = Seq(MessagePayload.User("first")) ++ output ++ results ++
              (if calls.nonEmpty then orderingFinal else Seq.empty)
            val allPayloads = firstPayloads ++ Seq(MessagePayload.User("second")) ++ orderingFinal
            assertEquals(first.session.messages.map(_.payload).toSeq, firstPayloads)
            assertEquals(first.newMessages.toSeq, firstPayloads)
            assertEquals(restored.messages, first.session.messages)
            assertEquals(stored.messages, second.session.messages)
            assertEquals(stored.messages.map(_.payload).toSeq, allPayloads)
            assertEquals(
              first.result.text,
              if calls.nonEmpty then "finished"
              else
                output.collect { case MessagePayload.Assistant(text, _) =>
                  text
                }.mkString
            )
            assertEquals(
              invocations,
              calls.map(call => ExternalFunctionCall(call.name, call.argumentsJson, Some(call.id))).toVector
            )
            assertEquals(seen.size, if calls.nonEmpty then 3 else 2)
            assertEquals(wirePayloads(seen.head), Seq(MessagePayload.User("first")))
            if calls.nonEmpty then
              assertEquals(wirePayloads(seen(1)), Seq(MessagePayload.User("first")) ++ output ++ results)
            assertEquals(wirePayloads(seen.last), firstPayloads :+ MessagePayload.User("second"))
            val ownerPositions = Set(1, allPayloads.size - orderingFinal.size) ++
              (if calls.nonEmpty then Set(1 + output.size + results.size) else Set.empty[Int])
            stored.messages.zipWithIndex.foreach { case (message, index) =>
              assertEquals(message.inference.nonEmpty, ownerPositions.contains(index))
              assertEquals(message.parentId, stored.messages.take(index).lastOption.map(_.id))
              assertEquals(message.id, MessageId.from(message.data))
            }
            val owners = stored.messages.flatMap(_.inference)
            assertEquals(owners.size, seen.size)
            assert(owners.forall(_.usage.contains(expected)))
            assertEquals(owners.map(_.turnId).distinct.size, seen.size)
            assertEquals(owners.map(_.executionId).distinct.size, 2)
          }
        }
      }
    }

  private def orderedReply(output: Seq[MessagePayload]): String = {
    val json = ujson.read(reply("responses").stripPrefix("data: ").trim)
    json("response")("output") = ujson.Arr.from(output.map {
      case MessagePayload.Assistant(text, _) =>
        ujson.Obj("type" -> "message", "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> text)))
      case MessagePayload.Reasoning(summary, continuation) =>
        ujson.Obj(
          "type" -> "reasoning",
          "id" -> continuation.itemId.get,
          "encrypted_content" -> continuation.encryptedContent,
          "summary" -> ujson.Arr.from(summary.map(text => ujson.Obj("type" -> "summary_text", "text" -> text)))
        )
      case MessagePayload.ToolCall(call) =>
        ujson.Obj(
          "type" -> "function_call",
          "id" -> call.providerItemId.get,
          "call_id" -> call.id.value,
          "name" -> call.name.value,
          "arguments" -> call.argumentsJson
        )
      case other => throw new IllegalArgumentException(s"Unexpected fixture output: $other")
    })
    "data: " + ujson.write(json) + "\n\n"
  }

  // Independently inspect the actual subsequent wire request, including exact IDs, arguments and opaque reasoning.
  private def wirePayloads(request: ujson.Value): Seq[MessagePayload] = request("input").arr.toVector.flatMap { item =>
    item.obj.get("type").map(_.str).getOrElse("message") match {
      case "message" =>
        item("role").str match {
          case "developer" => None
          case "user"      => Some(MessagePayload.User(item("content")(0)("text").str))
          case "assistant" => Some(MessagePayload.Assistant(item("content")(0)("text").str))
          case other       => throw new IllegalArgumentException(other)
        }
      case "reasoning" =>
        Some(
          MessagePayload.Reasoning(
            item("summary").arr.headOption.map(_("text").str),
            ProviderContinuation(
              fmgp.yallmo.model.llm.ProviderId.unsafe("openai-codex-responses"),
              Some(item("id").str),
              item("encrypted_content").str
            )
          )
        )
      case "function_call" =>
        Some(
          MessagePayload.ToolCall(
            FunctionCall(
              FunctionCallId.unsafe(item("call_id").str),
              FunctionKey.unsafe(item("name").str),
              item("arguments").str,
              Some(item("id").str),
              workspace = WorkspaceContext.Here
            )
          )
        )
      case "function_call_output" =>
        Some(
          MessagePayload.ToolOutput(
            FunctionGenericOutput(
              FunctionCallId.unsafe(item("call_id").str),
              probeKey,
              item("output").str,
              workspace = WorkspaceContext.Here
            )
          )
        )
      case other => throw new IllegalArgumentException(other)
    }
  }

  test("old filesystem envelopes remain readable and metadata replay never changes the hash") {
    withRoot { root =>
      run {
        for {
          storage <- StorageFS.open(root)
          original = Message(MessageData(user, None, Instant.EPOCH, MessagePayload.User("legacy")))
          _ <- storage.putMessage(original)
          reopened <- StorageFS.open(root)
          saved <- reopened.getMessage(original.id)
        } yield {
          assertEquals(saved, Some(original))
          assert(!Files.readString(root.resolve("objects.jsonl")).contains("inference"))
        }
      }
    }
  }

  private def configured(
      backend: String,
      client: Client,
      tools: Boolean = false,
      probeOverride: Option[AgentFunction[RunContext]] = None
  ): IO[YallmoError, AgentCatalog[Any]] = {
    val provider = if backend == "chat" then ProviderConfig.OAI("http://localhost:12345/v1")
    else
      ProviderConfig.ChatGPT(
        Some(OAuthCredentialsConfig(OpenAiCodexAuth.ProxyAccessToken, OpenAiCodexAuth.ProxyRefreshToken, 0L))
      )
    val config = AppConfig(
      agents = Map(
        agent -> AgentConfig(
          if backend == "chat" then "OAIAgent" else "ChatGPTAgent",
          Seq(connection),
          config = zio.json.ast.Json
            .Obj("model" -> zio.json.ast.Json.Str("fixture-model"), "systemPrompt" -> zio.json.ast.Json.Str("System"))
        )
      ),
      providers = Map(connection -> provider)
    )
    AgentCatalog
      .make(
        ConfigService.fixed(config),
        Chunk.empty[Agent[Any]],
        context = StaticContext[Any]("System", tools = if tools then Chunk(tool) else Chunk.empty),
        functionsFor = _ => if tools then Chunk(probeOverride.getOrElse(probe)) else Chunk.empty
      )
      .provideEnvironment(ZEnvironment(client))
  }

  private def reply(
      backend: String,
      toolCall: Boolean = false,
      withText: Boolean = false,
      rejected: Boolean = false
  ): String = {
    val inputName = if backend == "chat" then "prompt_tokens" else "input_tokens"
    val outputName = if backend == "chat" then "completion_tokens" else "output_tokens"
    val usage =
      ujson.Obj(inputName -> 24576, s"${inputName}_details" -> ujson.Obj("cached_tokens" -> 12288), outputName -> 500)
    if backend == "chat" then {
      if rejected then ujson.write(ujson.Obj("usage" -> usage, "choices" -> "PRIVATE_OUTPUT"))
      else {
        val message = ujson.Obj(
          "role" -> "assistant",
          "content" -> (if !toolCall || withText then ujson.Str("done") else ujson.Null)
        )
        if toolCall then
          message("tool_calls") = ujson.Arr(
            ujson.Obj(
              "id" -> "probe-1",
              "type" -> "function",
              "function" -> ujson.Obj("name" -> "probe", "arguments" -> "{}")
            )
          )
        ujson.write(ujson.Obj("usage" -> usage, "choices" -> ujson.Arr(ujson.Obj("message" -> message))))
      }
    } else {
      val output = Vector.newBuilder[ujson.Value]
      if toolCall then output += ujson.Obj("type" -> "reasoning", "encrypted_content" -> "PRIVATE_OUTPUT")
      if !toolCall || withText then
        output += ujson.Obj(
          "type" -> "message",
          "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> "done"))
        )
      if toolCall then
        output += ujson.Obj("type" -> "function_call", "call_id" -> "probe-1", "name" -> "probe", "arguments" -> "{}")
      "data: " + ujson.write(
        ujson.Obj(
          "type" -> (if rejected then "response.failed" else "response.completed"),
          "response" -> ujson.Obj(
            "status" -> (if rejected then "failed" else "completed"),
            "usage" -> usage,
            "output" -> ujson.Arr.from(output.result())
          )
        )
      ) + "\n\n"
    }
  }

  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      def request(
          version: Version,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (sslConfig, proxy)
        respond(Request(version = version, method = method, url = url, headers = headers, body = body))
      }
      def socket[Env1 <: Any](version: Version, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("No WebSocket calls")
      }
    })

  private def withRoot(test: Path => Unit): Unit = {
    val root = Files.createTempDirectory("yallmo-inference-usage-")
    try test(root)
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }
  private def run[E, A](effect: IO[E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
  private def withLogs[E, A](logs: CopyOnWriteArrayList[String])(effect: IO[E, A]): IO[E, A] = ZIO.scoped {
    val logger = ZLogger.default.map(line => { logs.add(line); () })
    (Runtime.removeDefaultLoggers >>> Runtime.addLogger(logger)).build *> effect
  }
  private class StorageProbe(delegate: Storage) extends Storage {
    override def getMessage(id: MessageId) = delegate.getMessage(id)
    def compareAndSetSessionHead(
        id: SessionId,
        expectedHead: Option[MessageId],
        newHead: Option[MessageId]
    ): IO[YallmoError, Session] =
      delegate.compareAndSetSessionHead(id, expectedHead, newHead)
    def listMessages = delegate.listMessages
    def putMessage(message: Message) = delegate.putMessage(message)
    def listBlobIds = delegate.listBlobIds
    def listSessions = delegate.listSessions
    def createSession(id: SessionId, agents: Seq[AgentId]) = delegate.createSession(id, agents)
    def createSession(id: SessionId, agents: Seq[AgentId], info: Option[SessionInfo]) =
      delegate.createSession(id, agents, info)
    def updateSessionInfo(id: SessionId, revision: Long, info: Option[SessionInfo]) =
      delegate.updateSessionInfo(id, revision, info)
    def setSessionArchived(id: SessionId, revision: Long, archived: Boolean) =
      delegate.setSessionArchived(id, revision, archived)
    def loadSession(id: SessionId) = delegate.loadSession(id)
    def addSessionAgent(id: SessionId, agentId: AgentId) = delegate.addSessionAgent(id, agentId)
    def putMessagesAndUpdateSession(id: SessionId, head: Option[MessageId], messages: Seq[Message]) =
      delegate.putMessagesAndUpdateSession(id, head, messages)
    def putBlob(blob: Blob) = delegate.putBlob(blob)
    def getBlob(id: BlobId) = delegate.getBlob(id)
    def fork(at: MessageId, target: SessionId) = delegate.fork(at, target)
    def readBlob(id: BlobId, timeout: Duration) = delegate.readBlob(id, timeout)
    def beginBlobUpload(id: BlobId, size: Long) = delegate.beginBlobUpload(id, size)
  }
}
