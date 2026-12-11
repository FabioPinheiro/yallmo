package fmgp.yallmo.model

import fmgp.yallmo.orchestration.SessionId

/** Host-selected prompt-cache grouping, distinct from request/execution identity and retention policy. Session-derived
  * keys preserve the exact session ID: no hashing, truncation or hidden namespace. A key does not guarantee a cache hit
  * and is not an authorization or idempotency token.
  */
opaque type CacheKey = String

object CacheKey {

  /** Validates a custom key without changing its value. Backend-specific limits remain provider concerns. */
  def from(value: String): Either[String, CacheKey] =
    Either.cond(value.trim.nonEmpty, value, "cache key must not be blank")

  /** Stable across submissions and restarts; a fork's target session naturally has its own key. */
  def fromSession(id: SessionId): CacheKey = id.value

  extension (key: CacheKey) def value: String = key
}
