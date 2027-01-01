package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.{Message, MessageId}
import java.time.Instant
import scala.collection.immutable.TreeMap
import zio.Chunk

private[storage] final class MessagePageIndex private (
    byTime: MessagePageIndex.Entries,
    byParent: Map[MessageId, MessagePageIndex.Entries]
) {
  import MessagePageIndex.{Entries, emptyEntries, key}

  def updated(message: Message): MessagePageIndex = {
    val entryKey = key(message.timestamp, message.id)
    val children = message.parentId.fold(byParent) { parent =>
      byParent.updated(parent, byParent.getOrElse(parent, emptyEntries).updated(entryKey, message))
    }
    new MessagePageIndex(byTime.updated(entryKey, message), children)
  }

  def page(before: Option[(Instant, MessageId)], limit: Int): Chunk[Message] =
    pageFrom(byTime, before, limit)

  def pageChildren(parent: MessageId, before: Option[(Instant, MessageId)], limit: Int): Chunk[Message] =
    pageFrom(byParent.getOrElse(parent, emptyEntries), before, limit)

  def childCounts(ids: Chunk[MessageId]): Chunk[Int] =
    ids.map(id => byParent.get(id).fold(0)(_.size))

  private def pageFrom(entries: Entries, before: Option[(Instant, MessageId)], limit: Int): Chunk[Message] = {
    val messages = before match
      case None => entries.valuesIterator
      case Some((timestamp, id)) =>
        val cursor = key(timestamp, id)
        // iteratorFrom seeks to the inclusive bound in descending order; only the exact cursor can be skipped.
        entries.iteratorFrom(cursor).dropWhile(_._1 == cursor).map(_._2)
    Chunk.fromIterator(messages.take(limit))
  }
}

private[storage] object MessagePageIndex {
  private type Key = (Long, Int, String)
  private type Entries = TreeMap[Key, Message]

  private def key(timestamp: Instant, id: MessageId): Key =
    (timestamp.getEpochSecond, timestamp.getNano, MessageId.value(id))

  private val emptyEntries: Entries = TreeMap.empty[Key, Message](using Ordering[Key].reverse)
  val empty: MessagePageIndex = new MessagePageIndex(emptyEntries, Map.empty)
}
