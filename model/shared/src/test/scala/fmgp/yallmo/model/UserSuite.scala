package fmgp.yallmo.model

import munit.FunSuite
import zio.json.*

final class UserSuite extends FunSuite {
  private val hash =
    "pbkdf2-sha256$600000$5071be5d35e6a8a3274c320fd9630622$c9a2eec774d1b4f2a71879335dc71e7ebf655d762385791a69b407f34a4e92e1"

  test("User round-trips with mandatory id and secretHash") {
    val user = User(UserId("Alice"), hash)
    assertEquals(user.toJson, s"""{"id":"Alice","secretHash":"$hash","admin":false,"enableGitCommit":false}""")
    assertEquals(user.toJson.fromJson[User], Right(user))
    assertEquals(user.toJsonAST.flatMap(_.as[User]), Right(user))
  }

  test("User retains browser Auto-read without a provider or voice") {
    val user = User(UserId("fabio"), hash, defaultTTS = Some(User.DefaultTTS(autoRead = true)))
    assert(user.toJson.contains(""""defaultTTS":{"autoRead":true}"""))
    assertEquals(user.toJson.fromJson[User], Right(user))
  }

  test("User optionally retains a default recipient") {
    val user = User(UserId("fabio"), hash, Some(AgentId("sol")))
    assertEquals(user.toJson.fromJson[User], Right(user))
    assertEquals(user.toJsonAST.flatMap(_.as[User]), Right(user))
    assert(user.toJson.contains("\"defaultAgentId\":\"sol\""))
  }

  test("User legacy codecs default admin to false and retain explicit administrator configuration") {
    val legacy = s"""{"id":"Alice","secretHash":"$hash"}"""
    val administrator = User(UserId("Alice"), hash, admin = true)
    assertEquals(legacy.fromJson[User], Right(administrator.copy(admin = false)))
    assertEquals(legacy.fromJson[zio.json.ast.Json].flatMap(_.as[User]), Right(administrator.copy(admin = false)))
    assertEquals(administrator.toJson.fromJson[User], Right(administrator))
    assertEquals(administrator.toJsonAST.flatMap(_.as[User]), Right(administrator))
    assert(administrator.toJson.contains("\"admin\":true"))
  }

  test("User rejects missing, null or non-string secretHash and removed plaintext fields") {
    val invalid = List(
      "{}",
      s"""{"secretHash":"$hash"}""",
      s"""{"id":" ","secretHash":"$hash"}""",
      """{"id":"Alice"}""",
      """{"id":"Alice","secretHash":null}""",
      """{"id":"Alice","secretHash":42}""",
      """{"secret":"test-secret"}""",
      s"""{"id":"Alice","secretHash":"$hash","secret":"test-secret"}""",
      s"""{"id":"Alice","secretHash":"$hash","secret":null}""",
      s"""{"id":"Alice","secretHash":"$hash","unexpected":true}"""
    )
    invalid.foreach { json =>
      assert(json.fromJson[User].isLeft)
      assert(json.fromJson[zio.json.ast.Json].toOption.get.as[User].isLeft)
    }
  }
}
