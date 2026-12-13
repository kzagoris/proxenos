package io.github.kzagoris.proxenos.mcp

import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import jdk.net.ExtendedSocketOptions

/**
 * Peer-checking Unix domain socket listener for the Gemini MCP endpoint.
 *
 * Ktor CIO's `unixConnector` does not expose `SO_PEERCRED` on accepted channels. This bridge binds
 * the gateway-facing socket privately (`0600`), verifies its owner UID and group GID, grants
 * `0660` only after verification, checks `SO_PEERCRED` against [expectedGatewayUid] on every
 * accepted connection BEFORE reading any HTTP bytes, and forwards authorized connections to a
 * private `0600` internal Unix socket served by Ktor.
 */
internal class PeerCheckingUnixBridge(
  private val externalSocket: Path,
  private val internalSocket: Path,
  private val expectedGatewayUid: Int,
) {
  private val running = AtomicBoolean(false)
  private val activeChannels = ConcurrentHashMap.newKeySet<SocketChannel>()
  private var server: ServerSocketChannel? = null
  private var acceptThread: Thread? = null
  private val expectedUserName: String? = lookupUsernameForUid(expectedGatewayUid)

  fun start() {
    check(running.compareAndSet(false, true)) { "PeerCheckingUnixBridge already started on $externalSocket" }
    val parent = externalSocket.toAbsolutePath().parent
    if (parent != null) Files.createDirectories(parent)
    Files.deleteIfExists(externalSocket)

    val bound = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try {
      bound.bind(UnixDomainSocketAddress.of(externalSocket))
      // Bind privately first, verify owner and group, and grant 0660 only after checking both.
      Files.setPosixFilePermissions(externalSocket, PosixFilePermissions.fromString("rw-------"))
      verifyOwnerAndGroup(externalSocket, parent)
      Files.setPosixFilePermissions(externalSocket, PosixFilePermissions.fromString("rw-rw----"))
    } catch (failure: Throwable) {
      running.set(false)
      runCatching { bound.close() }
      runCatching { Files.deleteIfExists(externalSocket) }
      throw failure
    }

    server = bound
    acceptThread = Thread.ofVirtual().name("gemini-peer-accept").start {
      while (running.get()) {
        val client = try {
          bound.accept()
        } catch (_: IOException) {
          break
        }
        Thread.ofVirtual().name("gemini-peer-conn").start {
          handleConnection(client)
        }
      }
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { server?.close() }
    server = null
    activeChannels.forEach { channel -> runCatching { channel.close() } }
    activeChannels.clear()
    runCatching { acceptThread?.interrupt() }
    acceptThread = null
    runCatching { Files.deleteIfExists(externalSocket) }
  }

  private fun handleConnection(client: SocketChannel) {
    activeChannels.add(client)
    try {
      val authorized = try {
        val peerName = client.getOption(ExtendedSocketOptions.SO_PEERCRED).user().name
        peerName == expectedGatewayUid.toString() || (expectedUserName != null && peerName == expectedUserName)
      } catch (_: IOException) {
        false
      }
      if (!authorized) {
        runCatching { client.close() }
        return
      }
      val backend = try {
        SocketChannel.open(StandardProtocolFamily.UNIX).apply {
          connect(UnixDomainSocketAddress.of(internalSocket))
        }
      } catch (_: IOException) {
        runCatching { client.close() }
        return
      }
      activeChannels.add(backend)
      try {
        val reverse = Thread.ofVirtual().name("gemini-peer-pipe-res").start {
          pump(backend, client)
          runCatching { client.shutdownOutput() }
        }
        pump(client, backend)
        runCatching { backend.shutdownOutput() }
        runCatching { reverse.join(5_000) }
      } finally {
        activeChannels.remove(backend)
        runCatching { backend.close() }
      }
    } finally {
      activeChannels.remove(client)
      runCatching { client.close() }
    }
  }

  private fun pump(source: SocketChannel, destination: SocketChannel) {
    val buffer = ByteBuffer.allocate(16 * 1024)
    try {
      while (running.get()) {
        buffer.clear()
        val read = source.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        buffer.flip()
        while (buffer.hasRemaining()) {
          destination.write(buffer)
        }
      }
    } catch (_: IOException) {
      // Closed by peer or stop().
    }
  }

  private fun verifyOwnerAndGroup(socket: Path, parent: Path?) {
    val socketUid = Files.getAttribute(socket, "unix:uid") as Int
    val socketGid = Files.getAttribute(socket, "unix:gid") as Int
    val expectedUid = currentProcessUid()
    if (expectedUid != null && socketUid != expectedUid) {
      throw IOException("Gemini socket $socket is owned by UID $socketUid, expected Runtime UID $expectedUid.")
    }
    if (parent != null && Files.isDirectory(parent)) {
      val parentGid = Files.getAttribute(parent, "unix:gid") as Int
      if (socketGid != parentGid) {
        throw IOException("Gemini socket $socket has group GID $socketGid, expected directory group GID $parentGid.")
      }
    }
  }

  companion object {
    internal fun currentProcessUid(): Int? = try {
      Files.readAllLines(Path.of("/proc/self/status"))
        .firstOrNull { it.startsWith("Uid:") }
        ?.removePrefix("Uid:")
        ?.trim()
        ?.split(Regex("\\s+"))
        ?.firstOrNull()
        ?.toIntOrNull()
    } catch (_: IOException) {
      null
    }

    internal fun lookupUsernameForUid(uid: Int): String? = try {
      Files.readAllLines(Path.of("/etc/passwd"))
        .asSequence()
        .map { it.split(':') }
        .firstOrNull { it.size >= 3 && it[2].toIntOrNull() == uid }
        ?.get(0)
    } catch (_: IOException) {
      null
    }
  }
}
