package fmgp.yallmo.webharness

import fmgp.yallmo.model.AgentId
import fmgp.yallmo.model.llm.AudioLanguage
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.scalajs.js
import scala.concurrent.{ExecutionContext, Future}

/** One ordered, non-replaying recording over the existing authenticated RPC connection. */
private[webharness] final class LiveAudioClient(client: OrchestratorWSClient)(using ExecutionContext) {
  def start(agentId: AgentId, nonce: String, language: AudioLanguage, listener: AudioUpdated.Params => Unit): Job = {
    val remove = client.listenAudio(nonce, listener)
    new Job(client.startAudio(AudioStart.Params(agentId, nonce, Some(language))), remove, client.connectionVersion)
  }
  final class Job private[LiveAudioClient] (
      val started: Future[AudioStart.Result],
      remove: () => Unit,
      connection: Long
  ) {
    private var next = 0L
    private var active = true
    private var appending = false
    def append(bytes: Array[Byte]): Future[Unit] = {
      if !active || appending || bytes.isEmpty || bytes.length > 6400 || bytes.length % 2 != 0 then
        Future.failed(new IllegalStateException("Invalid live audio admission"))
      else {
        appending = true
        started
          .flatMap { result =>
            if !active || connection != client.connectionVersion then
              Future.failed(new IllegalStateException("Recording cancelled"))
            else {
              val encoded =
                js.Dynamic.global.btoa(bytes.iterator.map(b => (b & 0xff).toChar).mkString).asInstanceOf[String]
              client.appendAudio(AudioAppend.Params(result.recordingId, next, encoded)).map { ack =>
                if ack.nextSequence != next + 1 then
                  throw new IllegalStateException("Invalid audio admission acknowledgement")
                next = ack.nextSequence
              }
            }
          }
          .andThen { case _ => appending = false }
      }
    }
    def finish(): Future[Unit] = started.flatMap { result =>
      if !active || appending || connection != client.connectionVersion then
        Future.failed(new IllegalStateException("Recording cancelled"))
      else client.finishAudio(AudioFinish.Params(result.recordingId, next - 1)).map(_ => ())
    }
    def close(): Unit = { active = false; remove() }
    def cancel(): Unit = {
      close()
      started.foreach { result =>
        if connection == client.connectionVersion then {
          val _ = client.cancelAudio(AudioCancel.Params(result.recordingId))
        }
      }
    }
  }
}
