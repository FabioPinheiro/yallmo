package fmgp.yallmo.webharness

import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import zio.Chunk
import munit.FunSuite
import zio.json.*

final class ViewWebSuite extends FunSuite {
  test("all tabs round-trip through hash navigation") {
    ViewRoute.tabs.foreach { page =>
      assertEquals(ViewRoute.parse(page.href), page)
    }
    assertEquals(ViewRoute.parse("#/chat"), ViewRoute.Chat)
    assertEquals(ViewRoute.Chat.href, "#/chat")
    assertEquals(ViewRoute.parse("#/sdlc"), ViewRoute.Sdlc)
    assertEquals(ViewRoute.Sdlc.title, "SDLC")
    assertEquals(ViewRoute.Sdlc.href, "#/sdlc")
    assertEquals(ViewRoute.parse("#/providers"), ViewRoute.Providers)
    assertEquals(ViewRoute.Providers.title, "Providers")
    assertEquals(ViewRoute.Providers.href, "#/providers")
  }

  test("empty, unknown and former Sessions hashes fall back to Chat") {
    List("", "#/", "#/unknown", "#/sessions", "#/sessions/", "#/sessions/existing", "#/sessions/%ZZ").foreach { hash =>
      assertEquals(ViewRoute.parse(hash), ViewRoute.Chat)
    }
    assertEquals(ViewRoute.tabs.toSet, ViewRoute.values.toSet)
  }

  test("Graph Explorer is a separate tab next to Graph without a shortcut") {
    assertEquals(ViewRoute.parse("#/graph"), ViewRoute.Graph)
    assertEquals(ViewRoute.parse("#/graph-explorer"), ViewRoute.GraphExplorer)
    assertEquals(ViewRoute.GraphExplorer.title, "Graph Explorer")
    assertEquals(ViewRoute.tabs.take(3), List(ViewRoute.Chat, ViewRoute.Graph, ViewRoute.GraphExplorer))
    assertEquals(ViewRoute.GraphExplorer.command.id, "graph-explorer")
    assertEquals(ViewRoute.GraphExplorer.command.shortcut, None)
  }

  test("navigation shortcuts come from typed catalog actions and preserve remaining bindings") {
    assertEquals(ViewRoute.tabs.flatMap(_.command.shortcut), List("1", "4", "5", "p", "6", "7", "8"))
    assertEquals(
      ViewRoute.tabs.slice(3, 7),
      List(ViewRoute.Agents, ViewRoute.Skills, ViewRoute.Providers, ViewRoute.Blobs)
    )
    assertEquals(ViewRoute.Skills.command.shortcut, None)
    assertEquals(ViewRoute.parse("#/skills/scala-developer"), ViewRoute.Skills)
  }

  test("only function calls and outputs pretty-print valid JSON, without changing invalid JSON or text") {
    val raw = """{"result":[1,2],"ok":true}"""
    val pretty = MessageText.format("tool_call", raw)
    assert(pretty.contains("\n"))
    assertEquals(pretty.fromJson[zio.json.ast.Json], raw.fromJson[zio.json.ast.Json])
    assertEquals(MessageText.format("tool_result", raw), pretty)
    assertEquals(MessageText.format("tool_result", "not JSON\n<untrusted>"), "not JSON\n<untrusted>")
    assertEquals(MessageText.format("assistant", raw), raw)
    assertEquals(MessageText.format("user", raw), raw)
  }

  test("message timestamps use UTC seconds without ISO separators or fractional seconds") {
    List(
      "2026-10-31T13:28:57.307235756Z" -> "2026-10-31 13:28:57",
      "2026-01-02T03:04:05Z" -> "2026-01-02 03:04:05",
      "2026-12-31T23:59:59.999999999Z" -> "2026-12-31 23:59:59"
    ).foreach { (input, expected) =>
      assertEquals(MessageText.formatTimestamp(java.time.Instant.parse(input)), expected)
    }
  }

  test("tool cards always start collapsed") {
    List("tool_call", "tool_result").foreach { role =>
      assert(MessageText.startsCollapsed(role, "ok"))
      assert(MessageText.startsCollapsed(role, ""))
    }
  }

  List("user", "assistant").foreach { role =>
    test(s"$role messages start expanded regardless of content length") {
      List("", "short text", "x" * 1201, List.fill(17)("line").mkString("\n")).foreach { text =>
        assert(!MessageText.startsCollapsed(role, text))
      }
    }
  }

  test("long content collapses by character count or line count") {
    assert(!MessageText.isLong("short text"))
    assert(!MessageText.isLong("x" * 1200))
    assert(MessageText.isLong("x" * 1201))
    assert(!MessageText.isLong(List.fill(16)("line").mkString("\n")))
    assert(MessageText.isLong(List.fill(17)("line").mkString("\n")))
    assert(MessageText.isLong(MessageText.format("tool_result", "[" + List.fill(20)("1").mkString(",") + "]")))
  }

  test("the shared JVM/JS contract decodes transcript text and attachment references") {
    val json =
      """{"id":"main","agentIds":["human"],"messages":[{"id":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","agentId":"human","timestamp":"2026-01-01T00:00:00Z","role":"user","content":"<script>not HTML</script>","blobIds":["00000000-0000-0000-0000-000000000001"]}]}"""
    val result = json.fromJson[SessionSnapshot]
    assertEquals(result.map(_.messages.head.content), Right(Some("<script>not HTML</script>")))
    assertEquals(result.map(_.messages.head.parentId), Right(None))
    assertEquals(result.flatMap(value => value.toJson.fromJson[SessionSnapshot]), result)
  }

  test("API failures and empty session lists decode without browser dependencies") {
    assertEquals(
      """{"jsonrpc":"2.0","id":"r1","error":{"code":-32004,"message":"Not found"}}"""
        .fromJson[JsonRpc.Failure]
        .map(_.error),
      Right(JsonRpc.Error(ErrorCode.NotFound, "Not found"))
    )
    assertEquals("[]".fromJson[SessionsList.Result], Right(Chunk.empty))
    assert("not JSON".fromJson[SessionSnapshot].isLeft)
  }
}
