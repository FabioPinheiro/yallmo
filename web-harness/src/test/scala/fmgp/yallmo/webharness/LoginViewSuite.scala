package fmgp.yallmo.webharness

import munit.FunSuite

final class LoginViewSuite extends FunSuite {
  test("transient session-check failures retain the mounted user; a definite expiry clears it") {
    import scala.util.{Failure, Success}
    val failure = Failure(new RuntimeException("Network unavailable"))
    assertEquals(LoginView.checkedUser(Some("Fabio"), failure), Some("Fabio"))
    assertEquals(LoginView.checkedUser(None, failure), None)
    assertEquals(LoginView.checkedUser(Some("Fabio"), Success(None)), None)
    assertEquals(LoginView.checkedUser(Some("Fabio"), Success(Some("Fabio"))), Some("Fabio"))
  }

  test("session restoration accepts only a nonempty server username") {
    assertEquals(LoginView.username("""{"username":"Fabio"}"""), Some("Fabio"))
    for body <- List("{}", "null", "not-json", """{"username":""}""", """{"username":42}""") do
      assertEquals(LoginView.username(body), None)
  }
}
