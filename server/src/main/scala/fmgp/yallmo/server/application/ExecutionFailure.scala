package fmgp.yallmo.server.application

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.server.protocol.YallmoProtocol.{ApplicationError, ExecutionIssue}

/** Only typed execution failures cross the application boundary; exception text and provider identities do not. */
private[application] object ExecutionFailure {
  def applicationError(error: YallmoError, fallback: ApplicationError): ApplicationError =
    classify(error).fold(fallback) { issue =>
      ApplicationError(issue.code, s"${issue.guidance} ${fallback.message}. No automatic retry")
    }

  @scala.annotation.tailrec
  private def classify(error: YallmoError): Option[ExecutionIssue] = error match {
    case YallmoError.AgentExecutionFailed(_, _, cause: YallmoError) => classify(cause)
    case _: YallmoError.ProviderQuotaExceeded                       => Some(ExecutionIssue.QuotaExceeded)
    case _: YallmoError.ProviderRateLimited                         => Some(ExecutionIssue.RateLimited)
    case _: YallmoError.ProviderTooManyRequests                     => Some(ExecutionIssue.TooManyRequests)
    case _: YallmoError.ProviderTimedOut                            => Some(ExecutionIssue.ProviderTimedOut)
    case _: YallmoError.AgentTimedOut                               => Some(ExecutionIssue.AgentTimedOut)
    case _                                                          => None
  }
}
