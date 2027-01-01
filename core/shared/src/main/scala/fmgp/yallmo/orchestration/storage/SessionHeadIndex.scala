package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.{SessionId, SessionPointer, SessionRef}
import scala.collection.immutable.TreeMap
import zio.Chunk

private[storage] final class SessionHeadIndex private (
    byHead: Map[MessageId, TreeMap[SessionId, Option[String]]],
    byId: TreeMap[SessionId, SessionPointer]
) {
  import SessionHeadIndex.sessionIdOrdering

  def lookup(ids: Chunk[MessageId], perHead: Int): Chunk[Chunk[(SessionId, Option[String])]] =
    ids.map(id => byHead.get(id).fold(Chunk.empty)(sessions => Chunk.fromIterator(sessions.iterator.take(perHead))))

  def page(after: Option[SessionId], limit: Int): Chunk[SessionPointer] = {
    val pointers = after match
      case None     => byId.valuesIterator
      case Some(id) => byId.iteratorFrom(id).dropWhile(_._1 == id).map(_._2)
    Chunk.fromIterator(pointers.take(limit))
  }

  def updated(id: SessionId, previous: Option[SessionRef], next: SessionRef): SessionHeadIndex = {
    val previousHead = previous.flatMap(_.head)
    val sameHead = previousHead == next.head
    val title = next.info.flatMap(_.title)
    val sameTitle = previous.flatMap(_.info).flatMap(_.title) == title
    val archived = next.meta.flatMap(_.archivedAt).nonEmpty
    val sameArchive = previous.flatMap(_.meta).flatMap(_.archivedAt).nonEmpty == archived
    if previous.nonEmpty && sameHead && sameTitle && sameArchive then this
    else {
      val heads =
        if sameHead && (next.head.isEmpty || sameTitle) then byHead
        else {
          val removed = previousHead.filterNot(next.head.contains).fold(byHead) { head =>
            val sessions = byHead(head).removed(id)
            if sessions.isEmpty then byHead.removed(head) else byHead.updated(head, sessions)
          }
          next.head.fold(removed) { head =>
            val sessions = removed.getOrElse(head, TreeMap.empty[SessionId, Option[String]])
            removed.updated(head, sessions.updated(id, title))
          }
        }
      new SessionHeadIndex(heads, byId.updated(id, SessionPointer(id, next.head, title, archived)))
    }
  }
}

private[storage] object SessionHeadIndex {
  private given sessionIdOrdering: Ordering[SessionId] = Ordering.by(_.value)

  val empty: SessionHeadIndex = new SessionHeadIndex(Map.empty, TreeMap.empty)
}
