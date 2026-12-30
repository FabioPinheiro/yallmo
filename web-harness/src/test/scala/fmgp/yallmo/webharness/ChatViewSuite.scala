package fmgp.yallmo.webharness

import munit.FunSuite
import fmgp.yallmo.clientharness.KeyInput
import fmgp.yallmo.orchestration.{SessionId, SessionInfo, SessionSummary}
import fmgp.yallmo.server.protocol.YallmoProtocol.SessionSnapshot

final class ChatViewSuite extends FunSuite {
  test("only desktop plain Enter sends; Shift+Enter, IME and former Ctrl/Cmd shortcuts do not") {
    def sends(
        key: String = "Enter",
        shift: Boolean = false,
        ctrl: Boolean = false,
        meta: Boolean = false,
        alt: Boolean = false,
        composing: Boolean = false
    ): Boolean =
      ChatView.shouldSend(KeyInput(key, shift, ctrl, meta, alt, composing), mobile = false)

    assert(sends())
    assert(!ChatView.shouldSend(KeyInput("Enter"), mobile = true))
    assert(!sends(shift = true))
    assert(!sends(composing = true))
    assert(!sends(ctrl = true))
    assert(!sends(meta = true))
    assert(!sends(alt = true))
    assert(!sends(key = "a"))
  }
  test("turn elapsed time uses compact seconds, minutes and hours") {
    assertEquals(TurnProgress.duration(0), "0s")
    assertEquals(TurnProgress.duration(59), "59s")
    assertEquals(TurnProgress.duration(60), "1m 0s")
    assertEquals(TurnProgress.duration(3662), "1h 1m 2s")
  }
  test("header session name follows canonical title, inventory title, ID and new-conversation fallbacks") {
    assertEquals(ChatState().conversationName, "New conversation")
    val id = SessionId.unsafe("main")
    val inventory = SessionSummary(id, 0L, Nil, info = Some(SessionInfo(title = Some("  Inventory name  "))))
    val state =
      ChatState(active = "main", conversations = Map("main" -> ChatConversation()), sessions = List(inventory))
    assertEquals(state.conversationName, "Inventory name")
    val snapshot = SessionSnapshot(id, Nil, Nil, info = Some(SessionInfo(title = Some("Renamed session"))))
    assertEquals(
      state.copy(conversations = Map("main" -> ChatConversation(snapshot = Some(snapshot)))).conversationName,
      "Renamed session"
    )
    assertEquals(state.copy(sessions = Nil).conversationName, "main")
    assertEquals(
      state.copy(sessions = List(inventory.copy(info = Some(SessionInfo(title = Some(" ")))))).conversationName,
      "main"
    )
  }
}
