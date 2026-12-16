package fmgp.yallmo.webharness

/** Only existing-session clicks are contextual. New conversation explicitly opens Chat, preserving its local draft. */
private[webharness] final class SidebarSessionNavigation(
    route: () => ViewRoute,
    resumeChat: String => Unit,
    openChat: () => Unit,
    navigateGraph: String => Unit,
    closeSidebar: () => Unit
) {
  def select(id: String): Unit =
    if route() == ViewRoute.Graph then {
      navigateGraph(id)
      closeSidebar()
    } else {
      resumeChat(id)
      openChat()
    }
}
