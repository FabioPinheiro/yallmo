package fmgp.yallmo.fabiopinheiro.web

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** Conversational portfolio shell. Recipient selection belongs to the authenticated server handshake. */
object PortfolioPage {
  private def suggestedQuestion(
      category: String,
      question: String,
      enabled: Signal[Boolean],
      select: String => Unit
  ): HtmlElement =
    button(
      typ := "button",
      cls := "suggested-question",
      disabled <-- enabled.map(!_),
      span(cls := "suggestion-category", category),
      span(cls := "suggestion-text", question),
      span(cls := "suggestion-arrow", aria.hidden := true, "↗"),
      onClick --> { _ => select(question) }
    )

  def welcome(enabled: Signal[Boolean])(select: String => Unit): HtmlElement =
    div(
      cls := "welcome",
      div(cls := "welcome-symbol", aria.hidden := true, "✳"),
      p(cls := "eyebrow", "A conversational portfolio"),
      h2("Start with a question.", br(), span("Follow your curiosity.")),
      p(
        cls := "welcome-description",
        "Start a conversation, or choose a question below."
      ),
      div(
        cls := "suggestions",
        suggestedQuestion("The overview", "What have you built?", enabled, select),
        suggestedQuestion("Identity & systems", "Tell me about your identity work.", enabled, select),
        suggestedQuestion("Engineering decisions", "How did you approach search at Nezasa?", enabled, select),
        suggestedQuestion("Beyond the day job", "What are you experimenting with?", enabled, select)
      ),
      p(cls := "suggestion-note", "Pick a question to edit it below. Nothing is sent automatically.")
    )

  def render(chat: HtmlElement): HtmlElement =
    div(
      cls := "portfolio",
      a(
        cls := "skip-link",
        href := "#message",
        "Skip to message",
        onClick.preventDefault --> { _ =>
          // Focus without replacing the fragment that identifies the saved conversation.
          val target = Option(dom.document.getElementById("message"))
            .filter(element => !element.asInstanceOf[dom.HTMLInputElement].disabled)
            .orElse(Option(dom.document.getElementById("connection-action")))
          target.foreach(_.asInstanceOf[dom.HTMLElement].focus())
        }
      ),
      headerTag(
        cls := "site-header",
        div(cls := "brand", span(cls := "brand-mark", aria.hidden := true, "fp"), span("fábio pinheiro"))
      ),
      div(
        cls := "portfolio-layout",
        asideTag(
          cls := "profile",
          aria.label := "About Fábio Pinheiro",
          div(
            cls := "profile-main",
            p(cls := "eyebrow", "Hello, I’m"),
            h1("Fábio", br(), "Pinheiro", span(cls := "accent", ".")),
            p(cls := "profile-role", "Scala engineer.", br(), "Systems thinker.", br(), "Curious builder."),
            p(
              cls := "profile-description",
              "From distributed systems and decentralised identity to building products and exploring AI."
            ),
            div(cls := "profile-rule"),
            p(cls := "eyebrow context-heading", "Areas of experience"),
            ul(
              cls := "context-list",
              li(span("01"), "Identity & protocol design"),
              li(span("02"), "Search & data platforms"),
              li(span("03"), "Products, built end to end"),
              li(span("04"), "Open source & experiments")
            )
          ),
          div(
            cls := "profile-footer",
            span(cls := "small-star", aria.hidden := true, "✳"),
            p("Not another résumé page.", br(), span("A conversation, by design."))
          )
        ),
        div(
          cls := "chat-column",
          chat,
          p(
            cls := "page-footnote",
            "You’re chatting with an AI assistant about Fábio’s work. Ask for clarification whenever you need it."
          )
        )
      )
    )
}
