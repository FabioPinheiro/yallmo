package fmgp.yallmo.webharness

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.typedarray.Uint8Array

/** Chunk-emitting AudioWorklet capture, independent of legacy WAV capture. */
private[webharness] trait LiveVoiceRecorder {
  def available: Boolean
  def start(
      started: () => Unit,
      chunk: Array[Byte] => Future[Unit],
      complete: () => Unit,
      failed: String => Unit
  ): VoiceRecorder.Handle
}
private[webharness] object LiveVoiceRecorder {
  @js.native @JSGlobal("yallmoLiveVoiceRecorder")
  private object Browser extends js.Object {
    def available(): Boolean = js.native
    def start(callbacks: js.Object): NativeHandle = js.native
  }
  @js.native
  private trait NativeHandle extends js.Object {
    def stop(): Unit = js.native
    def cancel(): Unit = js.native
  }
  def browser(using ExecutionContext): LiveVoiceRecorder = new LiveVoiceRecorder {
    def available: Boolean = js.typeOf(js.Dynamic.global.yallmoLiveVoiceRecorder) != "undefined" && Browser.available()
    def start(
        started: () => Unit,
        chunk: Array[Byte] => Future[Unit],
        complete: () => Unit,
        failed: String => Unit
    ): VoiceRecorder.Handle = {
      val native = Browser.start(
        js.Dynamic.literal(
          onStarted = (() => started()): js.Function0[Unit],
          onChunk = (
              (bytes: Uint8Array) => chunk(Array.tabulate[Byte](bytes.length)(i => bytes(i).toByte)).toJSPromise
          ): js.Function1[Uint8Array, js.Promise[Unit]],
          onComplete = (() => complete()): js.Function0[Unit],
          onError = ((message: String) => failed(message)): js.Function1[String, Unit]
        )
      )
      new VoiceRecorder.Handle {
        def stop(): Unit = native.stop()
        def cancel(): Unit = native.cancel()
      }
    }
  }
}
