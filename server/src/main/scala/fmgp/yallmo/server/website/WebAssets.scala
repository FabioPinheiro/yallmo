package fmgp.yallmo.server.website

import scala.util.control.NonFatal

import zio.*
import zio.http.{Body, Request, Response, Status}

/** Static infrastructure only. Unknown application/API paths never fall back to SPA HTML. */
private[server] object WebAssets {
  private val diagramHashResource = "/web-harness/diagram-script-hashes.txt"

  /** A complete manifest is required: never authorize a partially valid or silently truncated build. */
  private[website] def parseDiagramScriptHashes(contents: Option[String]): Either[String, String] =
    contents.toRight("missing manifest").flatMap { text =>
      val hashes = text.linesIterator.toVector
      if hashes.size != 2 then Left("expected exactly two script hashes")
      else if !hashes.forall(_.matches("sha256-[A-Za-z0-9+/]{43}=")) then Left("malformed script hash")
      else if hashes.distinct.size != 2 then Left("duplicate script hashes")
      else Right(hashes.map(hash => s" '$hash'").mkString)
    }

  // Build-owned metadata, not request data or an endpoint. Fail closed and warn
  // once if packaging is broken; the rest of the application remains available.
  private lazy val diagramScriptHashes: String = {
    val loaded =
      try {
        val stream = getClass.getResourceAsStream(diagramHashResource)
        val contents =
          if stream == null then None
          else
            try Some(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
            finally stream.close()
        parseDiagramScriptHashes(contents)
      } catch {
        case NonFatal(_) => Left("unable to read manifest")
      }
    loaded.fold(
      reason => {
        java.lang.System
          .getLogger(getClass.getName)
          .log(
            java.lang.System.Logger.Level.WARNING,
            s"Diagram sandbox scripts disabled: $reason ($diagramHashResource). Rebuild/package the frontend."
          )
        ""
      },
      identity
    )
  }

  def response(request: Request): UIO[Response] = {
    val resource = request.path.encode.split("/", -1).toList match {
      case List("", "") | List("", "index.html") => Some("index.html")
      case "" :: "assets" :: rest if rest.nonEmpty && rest.forall(_.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) =>
        Some(("assets" :: rest).mkString("/"))
      case _ => None
    }
    resource match {
      case None       => ZIO.succeed(Response.text("Not found").status(Status.NotFound))
      case Some(name) =>
        ZIO
          .attemptBlocking {
            val stream = getClass.getResourceAsStream(s"/web-harness/$name")
            if stream == null then None
            else
              try Some(Chunk.fromArray(stream.readAllBytes()))
              finally stream.close()
          }
          .map {
            case Some(bytes) =>
              val mime =
                if name.endsWith(".html") then "text/html; charset=utf-8"
                else if name.endsWith(".js") then "text/javascript; charset=utf-8"
                else if name.endsWith(".css") then "text/css; charset=utf-8"
                else "application/octet-stream"
              Response(body = Body.fromChunk(bytes)).addHeader("Content-Type", mime)
            case None if name == "index.html" =>
              Response.text("SPA not packaged; use Vite or run server/bundle").status(Status.ServiceUnavailable)
            case None => Response.text("Not found").status(Status.NotFound)
          }
          .catchAllCause { cause =>
            ZIO
              .logErrorCause("SPA asset read failed", cause)
              .as(Response.text("Unable to read asset").status(Status.InternalServerError))
          }
    }
  }

  def secure(request: Request, response: Response): Response = {
    val host = request.headers.iterator
      .find(_.headerName.equalsIgnoreCase("Host"))
      .map(_.renderedValue)
      .filter(_.matches("(localhost|127\\.0\\.0\\.1):[0-9]{1,5}"))
    response
      .addHeader("Cache-Control", "no-store")
      .addHeader("X-Content-Type-Options", "nosniff")
      .addHeader("Referrer-Policy", "no-referrer")
      .addHeader("X-Frame-Options", "DENY")
      .addHeader(
        "Content-Security-Policy",
        // Only the standalone, build-owned workers may compile Wasm; neither can access RPC or nested workers.
        if request.path.encode.matches("/assets/(blood-ui-worker|graph-layout-worker)-[A-Za-z0-9_-]+\\.js") then
          "default-src 'none'; script-src 'wasm-unsafe-eval'; connect-src 'none'; worker-src 'none'; base-uri 'none'; frame-ancestors 'none'"
        else
          s"default-src 'none'; script-src 'self'$diagramScriptHashes; style-src 'self' 'unsafe-inline'; frame-src 'self'; media-src blob:; connect-src 'self'${host
              .fold("")(value => s" ws://$value")}; base-uri 'none'; frame-ancestors 'none'"
      )
  }
}
