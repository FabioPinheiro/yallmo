package fmgp.yallmo.server

import java.nio.charset.StandardCharsets.UTF_8
import munit.ZSuite
import zio.*
import zio.http.WebSocketFrame

final class WebSocketSupportSuite extends ZSuite {
  testZ("speech text and inline WAVs are redacted even in batches and responses") {
    ZIO.succeed {
      val traced = RpcWire.tracePayload(
        """[{"method":"speech.synthesize","params":{"text":"unique-private-selection"}},{"result":{"wavBase64":"private-audio-bytes"}}]"""
      )
      assert(!traced.contains("unique-private-selection"))
      assert(!traced.contains("private-audio-bytes"))
      assert(traced.contains("redacted"))
      assertEquals(RpcWire.MaxMessageBytes, 1024 * 1024)
    }
  }

  testZ("continuation bytes are decoded together even when UTF-8 is split across continuations") {
    for {
      text <- WebSocketText.make
      start <- text.accept(WebSocketFrame.Text("prefix ", false))
      bytes = Chunk.fromArray("🙂".getBytes(UTF_8))
      middle <- text.accept(WebSocketFrame.Continuation(bytes.take(2), false))
      end <- text.accept(WebSocketFrame.Continuation(bytes.drop(2), true))
      next <- text.accept(WebSocketFrame.Text("next"))
    } yield {
      assertEquals(start, None)
      assertEquals(middle, None)
      assertEquals(end, Some("prefix 🙂"))
      assertEquals(next, Some("next"))
    }
  }

  testZ("total message limits cover all fragments, not just each frame") {
    for {
      text <- WebSocketText.make
      _ <- text.accept(WebSocketFrame.Text("x" * (RpcWire.MaxMessageBytes - 1), false))
      exceeded <- text.accept(WebSocketFrame.Continuation(Chunk[Byte](1, 2), true)).either
    } yield assertEquals(exceeded.left.toOption.map(_.code), Some(1009))
  }

  testZ("unexpected continuation/binary/new text frames and invalid UTF-8 are rejected") {
    for {
      text <- WebSocketText.make
      unexpected <- text.accept(WebSocketFrame.Continuation(Chunk[Byte](1))).either
      binary <- text.accept(WebSocketFrame.Binary(Chunk[Byte](1))).either
      _ <- text.accept(WebSocketFrame.Text("prefix", false))
      newText <- text.accept(WebSocketFrame.Text("another message")).either
      invalid <- text.accept(WebSocketFrame.Continuation(Chunk[Byte](-1))).either
    } yield {
      assertEquals(unexpected.left.toOption.map(_.code), Some(1002))
      assertEquals(binary.left.toOption.map(_.code), Some(1003))
      assertEquals(newText.left.toOption.map(_.code), Some(1002))
      assertEquals(invalid.left.toOption.map(_.code), Some(1007))
    }
  }

  testZ("initial-fragment replacement characters are rejected instead of silently losing UTF-8 bytes") {
    for {
      text <- WebSocketText.make
      partial <- text.accept(WebSocketFrame.Text("\ufffd", false)).either
      complete <- text.accept(WebSocketFrame.Text("\ufffd", true))
    } yield {
      assertEquals(partial.left.toOption.map(_.code), Some(1007))
      assertEquals(complete, Some("\ufffd"))
    }
  }
}
