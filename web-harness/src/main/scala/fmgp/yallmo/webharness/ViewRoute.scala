package fmgp.yallmo.webharness

import fmgp.yallmo.clientharness.ControlAction
import fmgp.yallmo.model.MessageId

private[webharness] enum WasmTarget {
  case Picker
  case Build(id: MessageId)
  case Invalid
}

private[webharness] object WasmTarget {
  def href(id: MessageId): String = s"#/wasm/${MessageId.value(id)}"
  def parse(hash: String): WasmTarget =
    if hash == "#/wasm" then Picker
    else MessageId.from(hash.stripPrefix("#/wasm/")).fold(_ => Invalid, Build(_))
}

/** Small hash router: ordinary links provide bookmarks and back/forward without a routing dependency. */
enum ViewRoute(val title: String) {
  case Chat extends ViewRoute("Chat")
  case Graph extends ViewRoute("Conversation graph")
  case GraphExplorer extends ViewRoute("Graph Explorer")
  case Agents extends ViewRoute("Agents")
  case Skills extends ViewRoute("Skills")
  case Blobs extends ViewRoute("Blobs")
  case Wasm extends ViewRoute("WASM Apps")
  case Scalamode extends ViewRoute("Scalamode")
  case Sdlc extends ViewRoute("SDLC")
  case Providers extends ViewRoute("Providers")

  def command: ControlAction = this match {
    case Chat          => ControlAction.Chat
    case Graph         => ControlAction.Graph
    case GraphExplorer => ControlAction.GraphExplorer
    case Agents        => ControlAction.AgentRegistry
    case Skills        => ControlAction.Skills
    case Blobs         => ControlAction.Blobs
    case Wasm          => ControlAction.Wasm
    case Scalamode     => ControlAction.Scalamode
    case Sdlc          => ControlAction.Sdlc
    case Providers     => ControlAction.Providers
  }

  def href: String = this match {
    case Chat          => "#/chat"
    case Graph         => "#/graph"
    case GraphExplorer => "#/graph-explorer"
    case Agents        => "#/agents"
    case Skills        => "#/skills"
    case Blobs         => "#/blobs"
    case Wasm          => "#/wasm"
    case Scalamode     => "#/scalamode"
    case Sdlc          => "#/sdlc"
    case Providers     => "#/providers"
  }
}

object ViewRoute {
  val tabs: List[ViewRoute] =
    List(
      ViewRoute.Chat,
      ViewRoute.Graph,
      ViewRoute.GraphExplorer,
      ViewRoute.Agents,
      ViewRoute.Skills,
      ViewRoute.Providers,
      ViewRoute.Blobs,
      ViewRoute.Scalamode,
      ViewRoute.Sdlc,
      ViewRoute.Wasm
    )

  def parse(hash: String): ViewRoute = hash match {
    case "#/chat"                                                      => ViewRoute.Chat
    case "#/graph"                                                     => ViewRoute.Graph
    case "#/graph-explorer"                                            => ViewRoute.GraphExplorer
    case "#/agents"                                                    => ViewRoute.Agents
    case value if value == "#/skills" || value.startsWith("#/skills/") => ViewRoute.Skills
    case value if value == "#/wasm" || value.startsWith("#/wasm/")     => ViewRoute.Wasm
    case "#/blobs"                                                     => ViewRoute.Blobs
    case "#/scalamode"                                                 => ViewRoute.Scalamode
    case "#/sdlc"                                                      => ViewRoute.Sdlc
    case "#/providers"                                                 => ViewRoute.Providers
    case _                                                             => ViewRoute.Chat
  }
}
