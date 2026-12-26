package fmgp.yallmo.server.application

import fmgp.yallmo.orchestration.config.{
  ChatGPTConnectionConfig,
  Config,
  ConfigDocument,
  OAuthCredentialsConfig,
  ProviderConfig,
  ProviderId
}
import zio.*
import zio.json.*
import zio.json.ast.Json

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path, StandardCopyOption}
import java.nio.file.attribute.PosixFilePermissions
import scala.util.Try

/** File-backed provider management, independent of terminal input and runtime provider instances.
  *
  * Every operation reads the explicit file afresh. Writes are serialized within this service, not across factories or
  * processes: another writer racing between read and atomic replacement can still lose an update. Callers must
  * coordinate external writers. Existing files must be regular, non-symlink files in a trusted directory. Missing files
  * are not initialized here; startup owns initialization. Reads resolve explicit configuration environment references;
  * writes retain untouched references rather than persisting their values. No network or authentication is used.
  */
final class ProviderCatalog private (path: Path, lock: Semaphore) {
  import ProviderCatalog.*

  /** All configured providers, sorted by their stored IDs, with credential-safe display values only. */
  def list: IO[Error, Vector[Entry]] =
    read.map(snapshot =>
      snapshot.config.providers.toVector.sortBy(pair => ProviderId.value(pair._1)).map { case (id, definition) =>
        summarize(id, definition)
      }
    )

  /** Loads displayable configuration, never the credential-bearing ProviderConfig or serialized config. */
  def load(id: ProviderId): IO[Error, Option[Entry]] =
    read.map(_.config.providers.get(id).map(summarize(id, _)))

  /** Adds just one provider entry to the latest configuration tree, preserving YAML comments. Validation/duplicates
    * never write anything.
    *
    * This effect is lazy: abandoning a UI form without running add has no side effects. Once started, the blocking save
    * completes atomically even if the calling fiber is interrupted. ChatGPT creation accepts no credentials or endpoint
    * override; its absent endpoint selects the adapter's trusted default.
    */
  def add(id: String, definition: Creation): IO[Error, Entry] =
    for {
      providerId <- ZIO.fromEither(ProviderId.from(id).left.map(_ => Error.InvalidId))
      provider <- ZIO.fromEither(toProvider(definition))
      entry <- lock.withPermit {
        for {
          snapshot <- read
          _ <- ZIO.fail(Error.DuplicateId).when(snapshot.config.providers.contains(providerId))
          providers = snapshot.json.fields
            .collectFirst { case ("providers", value: Json.Obj) => value }
            .getOrElse(Json.Obj())
          providerJson <- ZIO.fromEither(provider.toJsonAST.left.map(_ => Error.InvalidConfig))
          updatedProviders = Json.Obj(providers.fields :+ (id -> providerJson))
          fields = snapshot.json.fields.filterNot(_._1 == "providers") :+ ("providers" -> updatedProviders)
          _ <- save(Json.Obj(fields), snapshot.document)
        } yield summarize(providerId, provider)
      }
    } yield entry

  /** Validates a login target without exposing its stored credentials or starting authentication. */
  def validateLoginTarget(id: ProviderId): IO[CredentialError, Entry] =
    for {
      snapshot <- read.mapError(CredentialError.Catalog(_))
      provider <- ZIO.fromEither(chatGptTarget(snapshot, id))
    } yield summarize(id, provider)

  /** Updates only credentials on an existing trusted ChatGPT profile in the latest tree.
    *
    * Uses the same lock and private atomic persistence as add; external writers still require coordination. A deleted,
    * converted or untrusted target is never recreated or given credentials. Callers must keep cancellation/timeouts
    * outside the commit phase so an atomic save cannot be reported as cancelled.
    */
  def updateChatGptCredentials(id: ProviderId, credentials: OAuthCredentialsConfig): IO[CredentialError, Entry] =
    for {
      stored <- ZIO.fromEither(validatedCredentials(credentials))
      entry <- lock.withPermit {
        for {
          snapshot <- read.mapError(CredentialError.Catalog(_))
          provider <- ZIO.fromEither(chatGptTarget(snapshot, id))
          credentialJson <- ZIO.fromEither(stored.toJsonAST.left.map(_ => CredentialError.InvalidCredentials))
          updated = Json.Obj(snapshot.json.fields.map {
            case ("providers", providers: Json.Obj) =>
              "providers" -> Json.Obj(providers.fields.map {
                case (key, value: Json.Obj) if key == ProviderId.value(id) =>
                  val fields = value.fields.map {
                    case ("credentials", _) => "credentials" -> credentialJson
                    case field              => field
                  }
                  key -> Json.Obj(
                    if fields.exists(_._1 == "credentials") then fields else fields :+ ("credentials" -> credentialJson)
                  )
                case field => field
              })
            case field => field
          })
          _ <- save(updated, snapshot.document).mapError(CredentialError.Catalog(_))
        } yield summarize(id, provider.copy(credentials = Some(stored)))
      }
    } yield entry

  private def read: IO[Error, Snapshot] =
    for {
      text <- ZIO
        .attemptBlocking {
          requireSafeTarget()
          Files.readString(path, UTF_8)
        }
        .mapError(_ => Error.ReadFailed)
      document <- ZIO.fromEither(ConfigDocument.parse(path, text).left.map(_ => Error.InvalidConfig))
    } yield Snapshot(document.json, document.config, document)

  private def requireSafeTarget(): Unit =
    if !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) then
      throw new IllegalArgumentException("Configuration must be a regular non-symlink file")

  private def save(json: Json.Obj, document: ConfigDocument): IO[Error, Unit] =
    ZIO
      .attemptBlocking {
        requireSafeTarget()
        // Some providers ignore initial attributes, so require POSIX support before creating the private temporary file.
        if !Files.getFileStore(path.getParent).supportsFileAttributeView("posix") then
          throw new UnsupportedOperationException("Private POSIX persistence is unavailable")
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val temporary = Files.createTempFile(path.getParent, ".yallmo-providers-", ".json", permissions)
        var published = false
        try {
          val rendered =
            document.render(json).fold(_ => throw new IllegalArgumentException("Invalid configuration"), identity)
          Files.writeString(temporary, rendered, UTF_8)
          requireSafeTarget()
          Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
          published = true
        } finally if !published then Files.deleteIfExists(temporary)
      }
      .mapError(_ => Error.SaveFailed)
      .uninterruptible
}

object ProviderCatalog {

  /** Creation intentionally has no OAuth or secret fields, nor a ChatGPT endpoint override. */
  enum Creation {
    case OAI(endpoint: String)
    case SherpaOnnx(endpoint: String)
    case ChatGPT
  }

  enum ProviderType {
    case OAI, ChatGPT, SherpaOnnx, LocalTts
  }

  /** Presence only, not a claim that credentials are current or usable. */
  enum CredentialStatus {
    case NotApplicable, LoggedOut, Configured
  }

  /** Safe values for menus/details. id is for lookup; use displayId when rendering untrusted configured IDs. */
  final case class Entry(
      id: ProviderId,
      displayId: String,
      providerType: ProviderType,
      endpoint: String,
      credentials: CredentialStatus
  ) {
    override def toString: String = s"Entry($displayId,$providerType,$endpoint,$credentials)"
  }

  /** Fixed errors deliberately omit input values, decoder diagnostics, filesystem exceptions and config contents. */
  enum Error {
    case InvalidId, InvalidEndpoint, DuplicateId, InvalidConfig, ReadFailed, SaveFailed
  }

  /** Login/update errors are separate so existing creation-only callers keep their exhaustive error handling. */
  enum CredentialError {
    case MissingProvider, NotChatGPT, InvalidCredentials
    case Catalog(error: Error)
  }

  /** Captures only a path and a per-instance lock. Does not read/create the file. */
  def make(path: Path): UIO[ProviderCatalog] =
    Semaphore.make(1).map(new ProviderCatalog(path.toAbsolutePath.normalize, _))

  private final case class Snapshot(json: Json.Obj, config: Config, document: ConfigDocument)

  private def chatGptTarget(snapshot: Snapshot, id: ProviderId): Either[CredentialError, ProviderConfig.ChatGPT] =
    snapshot.config.providers.get(id) match {
      case None                                   => Left(CredentialError.MissingProvider)
      case Some(provider: ProviderConfig.ChatGPT) =>
        Either.cond(
          ChatGPTConnectionConfig.isSubscription(provider),
          provider,
          CredentialError.Catalog(Error.InvalidEndpoint)
        )
      case Some(_) => Left(CredentialError.NotChatGPT)
    }

  private def validatedCredentials(value: OAuthCredentialsConfig): Either[CredentialError, OAuthCredentialsConfig] =
    Either.cond(
      ChatGPTConnectionConfig.validSubscriptionCredentials(value),
      value,
      CredentialError.InvalidCredentials
    )

  private def toProvider(creation: Creation): Either[Error, ProviderConfig] = creation match {
    case Creation.OAI(endpoint) =>
      Either.cond(httpUri(endpoint).isDefined, ProviderConfig.OAI(endpoint), Error.InvalidEndpoint)
    case Creation.ChatGPT              => Right(ProviderConfig.ChatGPT())
    case Creation.SherpaOnnx(endpoint) =>
      Either.cond(
        Try(new URI(endpoint)).toOption.exists(uri =>
          Set("ws", "wss").contains(uri.getScheme) && uri.getHost != null &&
            uri.getUserInfo == null && uri.getQuery == null && uri.getFragment == null && uri.getPath == "/stream"
        ),
        ProviderConfig.SherpaOnnx(endpoint),
        Error.InvalidEndpoint
      )
  }

  private def summarize(id: ProviderId, definition: ProviderConfig): Entry = definition match {
    case provider: ProviderConfig.LocalTts =>
      Entry(
        id,
        displayText(ProviderId.value(id)),
        ProviderType.LocalTts,
        displayEndpoint(provider.endpoint),
        CredentialStatus.NotApplicable
      )
    case _: ProviderConfig.SherpaOnnx =>
      Entry(
        id,
        displayText(ProviderId.value(id)),
        ProviderType.SherpaOnnx,
        "<configured speech endpoint>",
        CredentialStatus.NotApplicable
      )
    case provider: ProviderConfig.OAI =>
      Entry(
        id,
        displayText(ProviderId.value(id)),
        ProviderType.OAI,
        displayEndpoint(provider.endpoint),
        CredentialStatus.NotApplicable
      )
    case provider: ProviderConfig.ChatGPT =>
      val subscription = ChatGPTConnectionConfig.isSubscription(provider)
      Entry(
        id,
        displayText(ProviderId.value(id)),
        ProviderType.ChatGPT,
        displayEndpoint(provider.endpoint.getOrElse(ChatGPTConnectionConfig.SubscriptionEndpoint)),
        if !subscription then CredentialStatus.NotApplicable
        else if provider.credentials.isDefined then CredentialStatus.Configured
        else CredentialStatus.LoggedOut
      )
  }

  private def httpUri(endpoint: String): Option[URI] =
    Try(new URI(endpoint)).toOption.filter(uri =>
      Set("http", "https").contains(Option(uri.getScheme).getOrElse("").toLowerCase(java.util.Locale.ROOT)) &&
        Option(uri.getHost).exists(_.nonEmpty) && !endpoint.exists(unsafeCharacter)
    )

  private def displayEndpoint(endpoint: String): String =
    httpUri(endpoint).fold("<invalid endpoint>") { uri =>
      // Rebuild from parsed components: no URL userinfo, query, fragment, or decoder error can reach the terminal.
      val host = uri.getHost
      val port = if uri.getPort == -1 then "" else s":${uri.getPort}"
      displayText(s"${uri.getScheme}://$host$port${Option(uri.getRawPath).getOrElse("")}")
    }

  private def unsafeCharacter(char: Char): Boolean =
    Character.isISOControl(char) || Set(
      Character.FORMAT.toInt,
      Character.LINE_SEPARATOR.toInt,
      Character.PARAGRAPH_SEPARATOR.toInt
    )
      .contains(Character.getType(char))

  private def displayText(value: String): String = value.map(char => if unsafeCharacter(char) then '?' else char)

}
