package fmgp.yallmo.server.website

import fmgp.yallmo.server.application.TestServerApplication
import fmgp.yallmo.server.MainServer

import java.net.{InetSocketAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import munit.FunSuite
import zio.*
import zio.http.{Request, Response}

final class OrchestratorWebHostSuite extends FunSuite {
  private val http = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build()
  override def afterAll(): Unit = http.close()

  private def start: ZIO[Scope, Throwable, Int] =
    for {
      backend <- TestServerApplication.make()
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
    } yield port

  test("the WebSocket host serves packaged SPA assets and security headers") {
    run(ZIO.scoped {
      for {
        port <- start
        page <- get(port, "/")
        script <- get(port, "/assets/test.js")
      } yield {
        assertEquals(page.statusCode(), 200)
        assert(page.body().contains("app"))
        assertEquals(page.headers().firstValue("Content-Type").orElse(""), "text/html; charset=utf-8")
        assertEquals(script.statusCode(), 200)
        assertEquals(script.headers().firstValue("Content-Type").orElse(""), "text/javascript; charset=utf-8")
        assertEquals(page.headers().firstValue("Cache-Control").orElse(""), "no-store")
        assertEquals(page.headers().firstValue("X-Content-Type-Options").orElse(""), "nosniff")
        assertEquals(page.headers().firstValue("X-Frame-Options").orElse(""), "DENY")
        val csp = page.headers().firstValue("Content-Security-Policy").orElse("")
        assert(csp.contains(s"ws://127.0.0.1:$port"))
        assert(csp.contains("default-src 'none';"))
        assert(csp.contains("script-src 'self'")) // Only exact build-owned inline hashes; no unsafe-inline/eval/blob.
        assert(csp.contains("style-src 'self' 'unsafe-inline';")) // Mermaid's generated SVG styles.
        assert(csp.contains("frame-src 'self';"))
        assert(csp.contains("media-src blob:;"))
        assert(!csp.contains("img-src blob:")) // Diagrams never need images.
        assert(csp.contains("frame-ancestors 'none'"))
        assert(page.headers().firstValue("Access-Control-Allow-Origin").isEmpty)
      }
    })
  }

  test("diagram hash manifest accepts only a complete pair and rejects partial authorization") {
    val render = "sha256-" + "A".repeat(43) + "="
    val display = "sha256-" + "B".repeat(43) + "="
    assertEquals(WebAssets.parseDiagramScriptHashes(Some(s"$render\n$display\n")), Right(s" '$render' '$display'"))
    assertEquals(WebAssets.parseDiagramScriptHashes(Some(s"$render\r\n$display\r\n")), Right(s" '$render' '$display'"))
    assertEquals(WebAssets.parseDiagramScriptHashes(None), Left("missing manifest"))
    List("", render, s"$render\n$display\n$render", s"$render\n\n$display").foreach { manifest =>
      assertEquals(WebAssets.parseDiagramScriptHashes(Some(manifest)), Left("expected exactly two script hashes"))
    }
    List(s"invalid\n$display", s"$render\n $display", s"$render\nsha256-short=", s"$render\n'sha256-unsafe-inline'")
      .foreach { manifest =>
        assertEquals(WebAssets.parseDiagramScriptHashes(Some(manifest)), Left("malformed script hash"))
      }
    assertEquals(WebAssets.parseDiagramScriptHashes(Some(s"$render\n$render")), Left("duplicate script hashes"))
  }

  test("only the standalone Blood UI and Graph Explorer workers can compile Wasm, without network or child workers") {
    def policy(path: String) = WebAssets
      .secure(Request.get(path), Response.text("fixture"))
      .headers
      .iterator
      .find(_.headerName.equalsIgnoreCase("Content-Security-Policy"))
      .get
      .renderedValue

    List("/assets/blood-ui-worker-G2aD_5-x.js", "/assets/graph-layout-worker-G2aD_5-x.js").foreach { path =>
      val worker = policy(path)
      assert(worker.contains("script-src 'wasm-unsafe-eval';"), path)
      assert(worker.contains("connect-src 'none';"), path)
      assert(worker.contains("worker-src 'none';"), path)
      assert(!worker.contains("'unsafe-eval'"), path)
    }
    List(
      "/",
      "/index.html",
      "/assets/main.js",
      "/assets/blood-ui-worker-x.js.map",
      "/blood-ui-worker-x.js",
      "/assets/graph-layout-worker-x.js.map",
      "/assets/graph-layout-worker.js",
      "/assets/graph-layout-worker-.js",
      "/assets/graph-layout-worker-x.extra.js",
      "/graph-layout-worker-x.js"
    ).foreach { path => assert(!policy(path).contains("wasm-unsafe-eval"), path) }
  }

  test("diagram assets have no server-side framing exception") {
    List(
      "/assets/mermaid-renderer-0123456789abcdef.html",
      "/assets/mermaid-render-0123456789abcdef.js",
      "/diagram-script-hashes.txt",
      "/index.html"
    )
      .foreach { path =>
        val response = WebAssets.secure(Request.get(path), Response.text("fixture"))
        val headers = response.headers.iterator.map(header => header.headerName -> header.renderedValue).toMap
        assertEquals(headers.find(_._1.equalsIgnoreCase("X-Frame-Options")).get._2, "DENY")
        assert(headers.find(_._1.equalsIgnoreCase("Content-Security-Policy")).get._2.contains("frame-ancestors 'none'"))
      }
  }

  test("REST endpoints are gone; unknown paths/resources never fall back to SPA HTML") {
    run(ZIO.scoped {
      for {
        port <- start
        responses <- ZIO.foreach(
          List(
            "/api/messages",
            "/api/diagrams",
            "/api/mermaid",
            "/diagram-script-hashes.txt",
            "/assets/mermaid-renderer-0123456789abcdef.html",
            "/api/sessions",
            "/api/agents",
            "/api/blobs",
            "/api/blobs/id",
            "/api/sessions/main",
            "/assets/missing.js",
            "/assets/../api/messages",
            "/assets/../../fmgp/yallmo/server/OrchestratorWSServer.class",
            "/fmgp/yallmo/server/OrchestratorWSServer.class",
            "/assets/../../fmgp/yallmo/server/website/WebAssets.class",
            "/fmgp/yallmo/server/website/WebAssets.class"
          )
        )(path => get(port, path))
      } yield responses.foreach { response =>
        assertEquals(response.statusCode(), 404)
        assert(!response.body().contains("<html"))
      }
    })
  }

  test("dot segments are normalized by ZIO HTTP before static asset routing") {
    run(ZIO.scoped {
      for {
        port <- start
        responses <- ZIO.foreach(List("/assets/../index.html", "/assets/%2e%2e/index.html"))(get(port, _))
      } yield responses.foreach { response =>
        assertEquals(response.statusCode(), 200)
        assert(response.body().contains("app"))
      }
    })
  }

  test("trusted host accepts arbitrary Host and Origin without an allowlist") {
    run(ZIO.scoped {
      for {
        port <- start
        foreign <- get(port, "/", List("Origin" -> "https://browser.internal:9443"))
        nullOrigin <- get(port, "/assets/test.js", List("Origin" -> "null"))
        vite <- get(port, "/assets/test.js", List("Origin" -> "http://127.0.0.1:5173"))
        wrongHost <- ZIO.attemptBlocking {
          val socket = new Socket("127.0.0.1", port)
          try {
            socket.setSoTimeout(3000)
            socket.getOutputStream.write(
              "GET / HTTP/1.1\r\nHost: server.internal:8080\r\nConnection: close\r\n\r\n".getBytes(UTF_8)
            )
            new String(socket.getInputStream.readAllBytes(), UTF_8)
          } finally socket.close()
        }
      } yield {
        assertEquals(foreign.statusCode(), 200)
        assertEquals(nullOrigin.statusCode(), 200)
        assertEquals(vite.statusCode(), 200)
        assert(wrongHost.startsWith("HTTP/1.1 200"))
      }
    })
  }

  test("HTTP writes are rejected and the listener is scoped") {
    run {
      for {
        scope <- Scope.make
        port <- start.provideEnvironment(ZEnvironment(scope))
        response <- ZIO.attemptBlocking(
          http.send(
            HttpRequest
              .newBuilder(URI.create(s"http://127.0.0.1:$port/rpc"))
              .POST(HttpRequest.BodyPublishers.noBody())
              .build(),
            HttpResponse.BodyHandlers.ofString()
          )
        )
        _ <- scope.close(Exit.unit)
        refused <- ZIO.attemptBlocking {
          val socket = new Socket()
          try socket.connect(new InetSocketAddress("127.0.0.1", port), 1000)
          finally socket.close()
        }.either
      } yield {
        assertEquals(response.statusCode(), 403)
        assert(refused.isLeft)
      }
    }
  }

  test("the new standalone entry point retains validated storage/port options") {
    assertEquals(
      MainServer.parse(List("--config=config.json", "--storage", "sessions")),
      Right(MainServer.Options(Path.of("sessions"), Path.of("config.json")))
    )
    assertEquals(
      MainServer.parse(List("--config=config.json", "--storage", "sessions", "--port", "8081")),
      Right(MainServer.Options(Path.of("sessions"), Path.of("config.json"), 8081))
    )
    List("0", "65536", "not-a-number").foreach { port =>
      assert(MainServer.parse(List("--config=config.json", "--storage", "sessions", "--port", port)).isLeft)
    }
    assert(MainServer.parse(Nil).isLeft)
  }

  private def get(port: Int, path: String, headers: List[(String, String)] = Nil): Task[HttpResponse[String]] =
    fmgp.yallmo.server.TestWebSession.cookie(port).flatMap { cookie =>
      ZIO.attemptBlocking {
        val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
        request.header("Cookie", cookie)
        headers.foreach { case (name, value) => request.header(name, value) }
        http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
      }

    }

  private def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new AssertionError("Web host test timed out"))(10.seconds))
        .getOrThrowFiberFailure()
    }
}
