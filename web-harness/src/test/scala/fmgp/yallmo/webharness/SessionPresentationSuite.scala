package fmgp.yallmo.webharness

import fmgp.yallmo.orchestration.{SessionId, SessionInfo, SessionMetadata, SessionSummary}
import java.time.Instant
import munit.FunSuite

final class SessionPresentationSuite extends FunSuite {
  private val old = Instant.parse("2026-01-01T00:00:00Z")
  private val recent = old.plusSeconds(1)
  private def summary(id: String, meta: Option[SessionMetadata] = None): SessionSummary =
    SessionSummary(SessionId.unsafe(id), 0L, Nil, meta)

  test("sidebar hides archived sessions by default without dropping them from the inventory") {
    val legacy = summary("legacy")
    val active = summary("active", Some(SessionMetadata()))
    val archived = summary("archived", Some(SessionMetadata(archivedAt = Some(recent))))
    val inventory = List(legacy, active, archived)
    assertEquals(SessionPresentation.visible(inventory, false), List(legacy, active))
    assertEquals(SessionPresentation.visible(inventory, true), inventory)
    val restored = archived.copy(meta = Some(SessionMetadata(revision = 2L)))
    assertEquals(SessionPresentation.visible(List(restored), false), List(restored))
  }

  test("sidebar filter matches part of a title or ID, ignoring case and retaining inventory order") {
    val titled = summary("first").copy(info = Some(SessionInfo(title = Some("Research notes"))))
    val untitled = summary("research-backup")
    val archived = summary("old", Some(SessionMetadata(archivedAt = Some(recent))))
      .copy(info = Some(SessionInfo(title = Some("Research archive"))))
    val inventory = List(untitled, archived, titled, summary("other"))
    assertEquals(SessionPresentation.visible(inventory, false, "  rEsEaRcH  "), List(untitled, titled))
    assertEquals(SessionPresentation.visible(inventory, true, "RESEARCH"), List(untitled, archived, titled))
    assertEquals(SessionPresentation.visible(inventory, false, "first"), List(titled))
    assertEquals(SessionPresentation.visible(inventory, false, "no match"), Nil)
    assertEquals(SessionPresentation.visible(inventory, true, "  "), inventory)
  }

  test("updated date wins over creation date; creation is the fallback and unknown dates come last") {
    val updated = summary("z-updated", Some(SessionMetadata(createdAt = Some(old), updatedAt = Some(recent))))
    val created = summary("a-created", Some(SessionMetadata(createdAt = Some(old))))
    val unknown = summary("b-legacy")
    val empty = summary("a-empty", Some(SessionMetadata()))
    assertEquals(
      SessionPresentation.sorted(List(unknown, created, empty, updated)),
      List(updated, created, empty, unknown)
    )
  }

  test("equal dates and missing dates have a stable ascending ID tie-breaker") {
    val a = summary("a", Some(SessionMetadata(updatedAt = Some(recent))))
    val b = summary("b", a.meta)
    assertEquals(SessionPresentation.sorted(List(b, a)), List(a, b))
    assertEquals(SessionPresentation.sorted(List(summary("b"), summary("a"))), List(summary("a"), summary("b")))
  }

  test("sorting preserves sub-millisecond date precision") {
    val a = summary("a", Some(SessionMetadata(updatedAt = Some(recent))))
    val b = summary("b", Some(SessionMetadata(updatedAt = Some(recent.plusNanos(1)))))
    assertEquals(SessionPresentation.sorted(List(a, b)), List(b, a))
  }

  test("nonblank titles are trimmed and missing or blank titles fall back to the session ID") {
    assertEquals(
      SessionPresentation.displayName("session", Some(SessionInfo(title = Some("  Research  ")))),
      "Research"
    )
    for info <- List(None, Some(SessionInfo()), Some(SessionInfo(title = Some(" \n\t ")))) do
      assertEquals(SessionPresentation.displayName("session", info), "session")
  }
}
