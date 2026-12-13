package io.github.kzagoris.proxenos.mcp

import io.github.kzagoris.proxenos.coreapi.Operation
import io.github.kzagoris.proxenos.coreapi.OperationSpec
import io.github.kzagoris.proxenos.coreapi.Outcome
import io.github.kzagoris.proxenos.coreapi.WorkspaceOperations
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.unixConnector
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*

/**
 * The logical host the tunnel dials this Runtime by. It is never registered with
 * OpenAI and the user never sees it: it is a local flag the Runtime passes to the child it
 * launched, so the Runtime owns both ends of the coupling and **one value seeds
 * them**. Two fields that can disagree is exactly how the bare
 * `403 {"code":-32000,"message":"Invalid Host: ..."}` gets built.
 *
 * The scheme is fixed here rather than configured, because a user-editable `https://` is how
 * `http: server gave HTTP response to HTTPS client` gets built: `tunnel-client` terminates no
 * TLS on the way to a Unix socket, so it would be speaking TLS at a plaintext server. Neither
 * failure explains itself.
 */
data class LogicalHost(val name: String = DEFAULT) {
  /** The `--mcp.server-url` flag's URL half, which the Runtime hands the tunnel child. */
  val url: String get() = "http://$name$PATH"

  /**
   * What `mcpStreamableHttp` is given. The SDK's DNS-rebinding guard rejects any Host header
   * outside this list, and the tunnel forwards [name] in that header across the socket.
   */
  val allowedHosts: List<String> get() = listOf(name)

  companion object {
    /** The compiled-in constant. A `config.toml` override replaces this one value. */
    const val DEFAULT: String = "proxenos.internal"

    /** The SDK's own default endpoint path. `/`, `/api/mcp`, `/message` and `/sse` are 404. */
    const val PATH: String = "/mcp"
  }
}

/**
 * The catalog, served over a Unix domain socket. One of the two seams: this is
 * what the tunnel child dials into, and it carries the eleven and nothing else — the
 * management acts live behind the separate control socket, so raising an Access Level is not
 * something a conversation can attempt.
 *
 * [operations] arrives with its Origin already stamped in by the composition root, so
 * nothing here can claim an Origin that is not its own.
 */
/** Which MCP host profile this endpoint renders tools and metadata for. */
enum class McpClientProfile {
  /** ChatGPT over the OpenAI Secure MCP Tunnel, including `openai/fileParams` metadata. */
  ChatGpt,

  /** Gemini Chat over the local operator-managed HTTPS gateway, with independent metadata. */
  Gemini,
}

/**
 * Listener-side transport and binding guards for the Gemini MCP Unix socket.
 *
 * Enforces `SO_PEERCRED` peer UID verification before HTTP, exact `Host` and browser `Origin`
 * checks, `X-Proxenos-Binding` verification with immutable `Mcp-Session-Id` binding, and
 * streamed request body byte limits.
 */
data class GeminiTransportGuard(
  val expectedGatewayUid: Int,
  val expectedBindingId: () -> String?,
  val allowedOrigins: Set<String> = emptySet(),
  val maxBodyBytes: Long = 4L * 1024 * 1024,
  val internalSocket: Path,
)

class McpEndpoint(
  private val operations: WorkspaceOperations,
  /**
   * Where the socket is bound. A stale file left behind by a Runtime the machine took — the
   * case that leaves an Operation Lost — needs no unlinking by the caller: Ktor unlinks and
   * rebinds over it, which was measured rather than assumed.
   */
  private val socket: Path,
  private val logicalHost: LogicalHost = LogicalHost(),
  private val profile: McpClientProfile = McpClientProfile.ChatGpt,
  private val geminiGuard: GeminiTransportGuard? = null,
) {
  private var engine: EmbeddedServer<*, *>? = null
  private var bridge: PeerCheckingUnixBridge? = null
  private val sessionBindings = ConcurrentHashMap<String, String>()

  /** Binds the socket and returns; the calls arrive on the engine's own coroutines. */
  fun start() {
    check(engine == null) { "This endpoint is already serving $socket" }
    val guard = geminiGuard
    val ktorSocket = guard?.internalSocket ?: socket
    ktorSocket.parent?.let { Files.createDirectories(it) }
    sessionBindings.clear()

    // `unixConnector` is engine configuration, not an application module: it belongs in the
    // `configure` block, and the trailing lambda is the module. Ktor logs
    // `Responding at unix://0.0.0.0:80`, which is cosmetic and not a TCP bind.
    val started = embeddedServer(CIO, configure = { unixConnector(ktorSocket.toString()) }) {
      if (guard != null) {
        intercept(ApplicationCallPipeline.Plugins) {
          if (call.request.path() != LogicalHost.PATH) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@intercept finish()
          }
          val hostHeader = call.request.header(HttpHeaders.Host)
          if (hostHeader != logicalHost.name) {
            call.respondText("Forbidden: unexpected Host", status = HttpStatusCode.Forbidden)
            return@intercept finish()
          }
          val originHeader = call.request.header(HttpHeaders.Origin)
          if (originHeader != null && originHeader !in guard.allowedOrigins) {
            call.respondText("Forbidden: untrusted Origin", status = HttpStatusCode.Forbidden)
            return@intercept finish()
          }
          val expectedBinding = guard.expectedBindingId()
          val suppliedBinding = call.request.header(BINDING_HEADER)
          if (expectedBinding.isNullOrBlank() || suppliedBinding != expectedBinding) {
            call.respondText("Unauthorized: missing or mismatched binding", status = HttpStatusCode.Unauthorized)
            return@intercept finish()
          }
          val sessionId = call.request.header(MCP_SESSION_HEADER)
          if (!sessionId.isNullOrBlank()) {
            val boundTo = sessionBindings.putIfAbsent(sessionId, suppliedBinding)
            if (boundTo != null && boundTo != suppliedBinding) {
              call.respondText("Forbidden: session bound to another owner binding", status = HttpStatusCode.Forbidden)
              return@intercept finish()
            }
          }
          val contentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
          if (contentLength != null && contentLength > guard.maxBodyBytes) {
            call.respondText("Payload Too Large", status = HttpStatusCode.PayloadTooLarge)
            return@intercept finish()
          }
        }
        receivePipeline.intercept(ApplicationReceivePipeline.Before) { subject ->
          if (subject is ByteReadChannel) {
            val bounded = boundedChannel(subject, guard.maxBodyBytes)
            try {
              proceedWith(bounded)
            } catch (_: PayloadTooLargeException) {
              call.respondText("Payload Too Large", status = HttpStatusCode.PayloadTooLarge)
              finish()
            }
          }
        }
        sendPipeline.intercept(ApplicationSendPipeline.Before) {
          val responseSession = call.response.headers[MCP_SESSION_HEADER]
          val suppliedBinding = call.request.header(BINDING_HEADER)
          if (!responseSession.isNullOrBlank() && !suppliedBinding.isNullOrBlank()) {
            sessionBindings.putIfAbsent(responseSession, suppliedBinding)
          }
        }
      }
      mcpStreamableHttp(allowedHosts = logicalHost.allowedHosts) { server() }
    }
    engine = started
    started.start(wait = false)

    if (guard != null) {
      runCatching {
        if (Files.exists(ktorSocket)) {
          Files.setPosixFilePermissions(ktorSocket, PosixFilePermissions.fromString("rw-------"))
        }
      }
      val peerBridge = PeerCheckingUnixBridge(socket, ktorSocket, guard.expectedGatewayUid)
      try {
        peerBridge.start()
        bridge = peerBridge
      } catch (failure: Throwable) {
        started.stop(100, 1_000)
        engine = null
        runCatching { Files.deleteIfExists(ktorSocket) }
        throw failure
      }
    }
  }

  fun stop(gracePeriodMillis: Long = 1_000, timeoutMillis: Long = 5_000) {
    bridge?.stop()
    bridge = null
    sessionBindings.clear()
    engine?.stop(gracePeriodMillis, timeoutMillis)
    engine = null
    geminiGuard?.let { runCatching { Files.deleteIfExists(it.internalSocket) } }
  }

  private fun boundedChannel(source: ByteReadChannel, maxBytes: Long): ByteReadChannel =
    CoroutineScope(Dispatchers.IO).writer {
      val buffer = ByteArray(16 * 1024)
      var total = 0L
      while (!source.isClosedForRead) {
        val read = source.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) throw PayloadTooLargeException()
        channel.writeFully(buffer, 0, read)
      }
    }.channel

  /**
   * One MCP server per session, carrying the catalog as the core holds it. `listChanged` is
   * false and honest: the catalog is flat and static, and a dynamic one would ride on
   * `tools/list_changed` reaching ChatGPT, which is not established.
   */
  private fun server(): Server {
    val server = Server(
      serverInfo = Implementation(name = SERVER_NAME, version = SERVER_VERSION),
      options = ServerOptions(
        capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false)),
      ),
    )
    // Rendered from the catalog as data, entry by entry. A catalog entry added in the core
    // arrives here with nothing edited, which is the whole point of the core owning it.
    operations.catalog.forEach { spec ->
      server.addTool(
        name = spec.name,
        description = spec.description,
        inputSchema = spec.inputSchema(),
        outputSchema = spec.outputSchema(),
        toolAnnotations = spec.toolAnnotations(),
        meta = spec.providerMeta(profile),
      ) { request ->
        answer(spec, request.arguments)
      }
    }
    return server
  }

  /**
   * An operation-level problem is a tool result, never a JSON-RPC protocol error: the
   * model has to read it and act on it, and a protocol error is the client library's to
   * handle. Measured about this SDK, and why nothing here throws to make the distinction: a
   * handler that throws has its exception caught and returned as an `isError` result anyway,
   * and an unknown tool name is answered the same way before a handler is ever reached. So
   * the protocol-error lane is the SDK's own, for a malformed frame or an unknown method, and
   * this adapter never converts an Operation's outcome into one.
   */
  private suspend fun answer(spec: OperationSpec, arguments: JsonObject?): CallToolResult =
    when (val call = decode(spec, arguments)) {
      is ToolCall.Ready -> reply(call.operation, perform(call.operation))
      is ToolCall.Malformed -> text(call.complaint, isError = true)
      is ToolCall.Unbound -> text(
        "'${call.tool}' is in this connector's saved catalog, but the operation behind it is not in this build. " +
          "Refresh the connector's tools or recreate it, then use a new conversation. " +
          NOTHING_ATTEMPTED,
        isError = true,
      )
    }

  /** Capture conversion, so the Operation's own result type survives the star projection. */
  private suspend fun <R> perform(operation: Operation<R>): Outcome<R> = operations.perform(operation)

  private class PayloadTooLargeException : IOException("Request body exceeded maximum allowed bytes")

  companion object {
    const val SERVER_NAME = "proxenos"

    /** What the handshake reports. Packaging is what makes this a build fact. */
    const val SERVER_VERSION = "0.1.0"

    /** Gateway-injected owner binding header stripped from external callers before OAuth validation. */
    const val BINDING_HEADER = "X-Proxenos-Binding"

    const val MCP_SESSION_HEADER = "Mcp-Session-Id"
  }
}
