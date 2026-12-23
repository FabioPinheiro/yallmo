package fmgp.yallmo.tool

import net.schmizz.sshj.common.{Buffer, KeyType, SSHPacket}
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.method.AuthPublickey

import java.io.IOException
import java.net.{StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.security.{PrivateKey, PublicKey}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/** Minimal SSH-agent client for the `draft-miller-ssh-agent` protocol (the protocol `ssh-agent` and SBX's forwarded
  * agent speak). Only two messages are used: listing identities and asking the agent to sign. The private key never
  * leaves the agent process, and the socket path and key material are never logged or returned to a model.
  *
  * Every request opens its own connection to the agent socket and closes it immediately, so an agent restart between
  * reconnections cannot leave a stale handle and cancellation can interrupt the blocking read.
  */
private[tool] object SshAgent {

  /** One agent-held identity: the wire-format public key blob used to address it, and the parsed public key. */
  final case class Identity(blob: Array[Byte], publicKey: PublicKey) {
    override def toString: String = "SshAgent.Identity(<redacted>)"
  }

  private val RequestIdentities: Byte = 11
  private val IdentitiesAnswer: Byte = 12
  private val SignRequest: Byte = 13
  private val SignResponse: Byte = 14

  /** ssh-agent sign-request flags selecting the RSA signature hash when RSA keys are used. */
  private val RsaSha2_256: Int = 0x02
  private val RsaSha2_512: Int = 0x04

  /** OpenSSH caps agent messages; a larger reply is treated as a protocol failure rather than read unbounded. */
  private val MaxMessageBytes: Int = 256 * 1024
  private val MaxIdentities: Int = 64

  /** List the identities the agent holds. An empty vector is a valid answer, not a protocol error. */
  def identities(socket: Path): Vector[Identity] =
    val response = exchange(socket, Array(RequestIdentities))
    val buffer = new Buffer.PlainBuffer(response)
    if buffer.readByte() != IdentitiesAnswer then throw new IOException("SSH agent refused the identity request")
    val count = buffer.readUInt32AsInt()
    if count < 0 || count > MaxIdentities then throw new IOException("SSH agent reported an invalid identity count")
    Vector.fill(count) {
      val blob = buffer.readStringAsBytes()
      // The comment is user-chosen personal text; it is discarded rather than retained or reported.
      val _ = buffer.readStringAsBytes()
      Identity(blob, new Buffer.PlainBuffer(blob).readPublicKey())
    }

  /** Ask the agent to sign `data` with the identity identified by `blob`, returning the SSH wire signature bytes. */
  def sign(socket: Path, blob: Array[Byte], algorithm: String, data: Array[Byte]): Array[Byte] =
    val request = new Buffer.PlainBuffer()
      .putByte(SignRequest)
      .putString(blob)
      .putString(data)
      .putUInt32(signatureFlags(algorithm).toLong)
      .getCompactData
    val buffer = new Buffer.PlainBuffer(exchange(socket, request))
    if buffer.readByte() != SignResponse then throw new IOException("SSH agent refused the signature request")
    // The agent returns one signature blob: a nested `string algorithm, string signature` pair.
    val signed = new Buffer.PlainBuffer(buffer.readStringAsBytes())
    val signedAlgorithm = signed.readString()
    if signedAlgorithm != algorithm then
      throw new IOException("SSH agent signed with a different algorithm than negotiated")
    signed.readStringAsBytes()

  private def signatureFlags(algorithm: String): Int = algorithm match
    case "rsa-sha2-256" => RsaSha2_256
    case "rsa-sha2-512" => RsaSha2_512
    case _              => 0

  private def exchange(socket: Path, request: Array[Byte]): Array[Byte] =
    val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
    try
      channel.connect(UnixDomainSocketAddress.of(socket))
      writeFully(channel, ByteBuffer.wrap(ByteBuffer.allocate(4).putInt(request.length).array))
      writeFully(channel, ByteBuffer.wrap(request))
      val length = ByteBuffer.wrap(readFully(channel, 4)).getInt
      if length < 1 || length > MaxMessageBytes then throw new IOException("SSH agent sent an invalid message length")
      readFully(channel, length)
    finally channel.close()

  private def writeFully(channel: SocketChannel, source: ByteBuffer): Unit =
    while source.hasRemaining do
      if channel.write(source) < 0 then throw new IOException("SSH agent closed the connection while writing")

  private def readFully(channel: SocketChannel, length: Int): Array[Byte] =
    val target = ByteBuffer.allocate(length)
    while target.hasRemaining do
      if channel.read(target) < 0 then throw new IOException("SSH agent closed the connection before replying")
    target.array()

  /** sshj key provider backed by one agent identity: the public key is local, signing is remote. */
  final class AgentKeyProvider(socket: Path, identity: Identity, failures: AtomicBoolean) extends KeyProvider {
    override def getPublic: PublicKey = identity.publicKey

    override def getPrivate: PrivateKey = throw new IOException("SSH agent keys are not exportable")

    override def getType: KeyType = KeyType.fromKey(identity.publicKey)

    def sign(algorithm: String, data: Array[Byte]): Array[Byte] =
      try SshAgent.sign(socket, identity.blob, algorithm, data)
      catch
        case error: IOException =>
          failures.set(true)
          throw error

    override def toString: String = "SshAgent.AgentKeyProvider(<redacted>)"
  }

  /** sshj builds the `publickey` request; only the signature step is delegated to the agent. */
  final class AgentAuthPublickey(provider: AgentKeyProvider) extends AuthPublickey(provider) {
    override protected def putSig(buffer: SSHPacket): SSHPacket = {
      val keyType = KeyType.fromKey(provider.getPublic)
      // sshj's own negotiated signature algorithm name, e.g. `ssh-ed25519` or `rsa-sha2-512`.
      val algorithm = Option(params.getTransport.getClientKeyAlgorithms(keyType))
        .flatMap(_.asScala.headOption)
        .map(_.newSignature().getSignatureName)
        .getOrElse(throw new UserAuthException(s"No SSH key algorithm negotiated for $keyType"))
      val data = new Buffer.PlainBuffer()
        .putString(params.getTransport.getSessionID)
        .putBuffer(buffer)
        .getCompactData
      buffer.putSignature(algorithm, provider.sign(algorithm, data))
    }

    override def toString: String = "SshAgent.AgentAuthPublickey(<redacted>)"
  }
}
