package fmgp.yallmo.model

import fmgp.yallmo.orchestration.{RunContext, SessionId}
import munit.FunSuite
import scala.compiletime.testing.typeCheckErrors

final class CacheKeySuite extends FunSuite {
  test("session keys preserve the exact ID, including values longer than 64 characters") {
    for value <- List("main", "workspace.session-1", "session-" + "x" * 100) do {
      val id = SessionId.from(value).toOption.get
      assertEquals(CacheKey.fromSession(id).value, value)
      assertEquals(CacheKey.from(value).toOption.get, CacheKey.fromSession(id))
    }
  }

  test("custom keys reject blank values without normalizing accepted values") {
    for value <- List("", " ", "\t\n") do assert(CacheKey.from(value).isLeft)
    assertEquals(CacheKey.from(" custom key ").toOption.get.value, " custom key ")
  }

  test("cache keys cannot be confused with strings, sessions or execution IDs") {
    assert(typeCheckErrors("""
      import fmgp.yallmo.model.CacheKey
      val key: CacheKey = "main"
    """).nonEmpty)
    assert(typeCheckErrors("""
      import fmgp.yallmo.model.CacheKey
      import fmgp.yallmo.orchestration.SessionId
      val key: CacheKey = SessionId.unsafe("main")
    """).nonEmpty)
    assert(typeCheckErrors("""
      import fmgp.yallmo.model.{CacheKey, ExecutionId}
      val key: CacheKey = ExecutionId.fresh
    """).nonEmpty)
  }

  test("context copies and appends retain the independent cache key") {
    val key = CacheKey.fromSession(SessionId.unsafe("main"))
    val context = RunContext(executionId = Some(ExecutionId.fresh), cacheKey = Some(key))
    val appended = context.append(MessagePayload.User("first")).appendAll(List(MessagePayload.Assistant("next")))
    assertEquals(appended.cacheKey, Some(key))
    assertEquals(appended.copy(messages = Seq.empty).cacheKey, Some(key))
    assertEquals(RunContext(executionId = None).cacheKey, None)
  }
}
