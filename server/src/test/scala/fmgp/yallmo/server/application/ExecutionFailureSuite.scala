package fmgp.yallmo.server.application

import fmgp.yallmo.model.{AgentId, YallmoError}
import fmgp.yallmo.server.protocol.YallmoProtocol.ApplicationError
import munit.FunSuite
import zio.*
import zio.json.*

final class ExecutionFailureSuite extends FunSuite {
  private val fallback = ApplicationError("execution_failed", "Execution failed; refresh session before continuing")
  private val cases = List(
    (YallmoError.ProviderQuotaExceeded("PRIVATE provider"), "provider_quota_exceeded", "billing"),
    (YallmoError.ProviderRateLimited("PRIVATE provider"), "provider_rate_limited", "Wait"),
    (YallmoError.ProviderTooManyRequests("PRIVATE provider"), "provider_too_many_requests", "unknown"),
    (
      YallmoError.ProviderTimedOut("PRIVATE provider"),
      "provider_timed_out",
      "provider request timed out"
    ),
    (YallmoError.AgentTimedOut(123456.seconds), "agent_timed_out", "agent run budget")
  )

  cases.foreach { (error, code, guidance) =>
    test(s"$code maps direct and AgentExecutionFailed-wrapped failures without exception text") {
      val wrapped = YallmoError.AgentExecutionFailed(AgentId("PRIVATE agent"), "PRIVATE message", error)
      val nested = YallmoError.AgentExecutionFailed(AgentId("PRIVATE outer"), "PRIVATE outer message", wrapped)
      List(error, wrapped, nested).foreach { failure =>
        val result = ExecutionFailure.applicationError(failure, fallback)
        assertEquals(result.code, code)
        assert(result.message.contains(guidance))
        assert(result.message.contains("refresh session"))
        assert(result.message.contains("No automatic retry"))
        assert(!result.toJson.contains("PRIVATE"))
        assert(!result.toJson.contains("123456"))
      }
    }
  }

  test("unrecognized failures retain the exact generic fallback, without inspecting arbitrary causes or text") {
    val quota = YallmoError.ProviderQuotaExceeded("PRIVATE")
    val failures = List(
      YallmoError.HttpFailure("PRIVATE provider_quota_exceeded"),
      YallmoError.AgentExecutionFailed(AgentId("PRIVATE"), "PRIVATE", new RuntimeException("PRIVATE", quota)),
      YallmoError.Unexpected(quota),
      YallmoError.AgentExecutionFailed(AgentId("PRIVATE"), "PRIVATE", null)
    )
    failures.foreach(error => assertEquals(ExecutionFailure.applicationError(error, fallback), fallback))
  }
}
